package dev.pointsman.gateway.routing;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * THE WATCH FOR A FIFTH. Four times now the same shape has bitten: the vendors named in yaml get
 * the careful treatment and a row-backed provider's dynamically created instance inherits
 * whatever falls through - the missing half-open transition, the missing recording predicate,
 * the library-default retry, and a by-name breaker lookup that created the breaker before the
 * predicate could attach. Fixing them one at a time is how there was a fourth, so this test
 * refuses the shape itself, in the two places it can appear:
 * <ul>
 *   <li>every resilience4j facet in application.yml that names instances must also declare
 *       {@code configs.default}, because that is what a dynamic instance inherits;</li>
 *   <li>no production code may fetch a provider circuit breaker by name alone - only through
 *       {@link ProviderBreakers}, which creates it with the recording rule whoever looks first.</li>
 * </ul>
 */
class ResilienceDefaultsGuardTest {

    private static final Path YML = Path.of("src/main/resources/application.yml");
    private static final Path MAIN = Path.of("src/main/java");

    @Test
    @DisplayName("M-EVERY-NAMED-FACET-DECLARES-ITS-DEFAULT: what a row-backed provider inherits is written down")
    void everyResilienceFacetWithInstancesDeclaresADefault() throws IOException {
        List<String> lines = Files.readAllLines(YML);
        int start = lines.indexOf("resilience4j:");
        assertThat(start).as("resilience4j block present").isNotNegative();
        String facet = null;
        boolean hasInstances = false, hasDefault = false;
        List<String> missing = new ArrayList<>();
        for (int i = start + 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (!line.startsWith(" ") && !line.isBlank()) {
                break;   // next top-level key
            }
            Matcher m = Pattern.compile("^  ([a-z]+):\\s*$").matcher(line);
            if (m.matches()) {
                if (facet != null && hasInstances && !hasDefault) {
                    missing.add(facet);
                }
                facet = m.group(1);
                hasInstances = false;
                hasDefault = false;
                continue;
            }
            if (line.matches("^    instances:\\s*$")) {
                hasInstances = true;
            }
            if (line.matches("^      default:\\s*$")) {
                hasDefault = true;
            }
        }
        if (facet != null && hasInstances && !hasDefault) {
            missing.add(facet);
        }
        assertThat(missing)
                .as("resilience4j facets naming instances without configs.default (a row-backed "
                        + "provider's dynamic instance would inherit the library default)")
                .isEmpty();
    }

    @Test
    @DisplayName("M-NO-BY-NAME-BREAKER-LOOKUP: a provider breaker is only ever fetched through ProviderBreakers")
    void noProductionCodeFetchesAProviderBreakerByNameAlone() throws IOException {
        Pattern byName = Pattern.compile("\\.circuitBreaker\\(\\s*[A-Za-z_][\\w.()]*\\s*\\)");
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".java")).toList()) {
                if (file.endsWith("ProviderBreakers.java")) {
                    continue;
                }
                List<String> lines = Files.readAllLines(file);
                for (int i = 0; i < lines.size(); i++) {
                    if (byName.matcher(lines.get(i)).find()) {
                        offenders.add(file + ":" + (i + 1) + "  " + lines.get(i).strip());
                    }
                }
            }
        }
        assertThat(offenders)
                .as("by-name breaker lookups outside ProviderBreakers (each creates a breaker "
                        + "WITHOUT the recording rule when it is the first to look)")
                .isEmpty();
    }
}
