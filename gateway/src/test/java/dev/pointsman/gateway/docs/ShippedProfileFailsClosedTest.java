package dev.pointsman.gateway.docs;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M-SHIPPED-FAILS-CLOSED: in every shipped Compose profile, a model name that resolves to nothing the key may use is
 * REFUSED (400 model_unresolvable), not served by another model.
 *
 * <p>The instance (15 Oct 2026 release review): the application default {@code unknown-model: fallback-to-allowed}
 * served an unknown name, or a group whose members were all outside the key's allow set, from the cheapest allowed
 * model with a 200. Disclosed and billed as served, never outside the allow set, but every surveyed gateway and
 * provider (OpenAI, Bedrock, LiteLLM, OpenRouter, Kong) refuses such a name unless the operator configured a fallback.
 * The shipped profiles therefore set {@code resolve-only}; fallback is an explicit opt-in (globally or per key). The
 * bare-jar default is unchanged in this release (the qualified image is not rebuilt), which is why the guard reads the
 * Compose file: the profile is what a user runs.
 */
class ShippedProfileFailsClosedTest {

    private static Path repoFile(String relative) {
        Path fromModule = Path.of(relative);
        return Files.exists(fromModule) ? fromModule : Path.of("..").resolve(relative);
    }

    @Test
    @DisplayName("the shipped Compose profile defaults unresolvable model names to resolve-only (fail closed)")
    void composeDefaultIsResolveOnly() throws IOException {
        String base = Files.readString(repoFile("docker/docker-compose.yml"));
        Matcher m = Pattern.compile("(?m)^\\s+POINTSMAN_RESOLUTION_UNKNOWN_MODEL:\\s*\\$\\{POINTSMAN_RESOLUTION_UNKNOWN_MODEL:-([a-z-]+)}\\s*$")
                .matcher(base);
        assertThat(m.find()).as("docker-compose.yml sets POINTSMAN_RESOLUTION_UNKNOWN_MODEL on the gateway").isTrue();
        assertThat(m.group(1)).as("its default fails closed").isEqualTo("resolve-only");
        assertThat(m.find()).as("set exactly once").isFalse();
    }

    @Test
    @DisplayName("no shipped overlay switches the profile back to fallback-to-allowed")
    void noOverlayReopensTheFallback() throws IOException {
        for (String overlay : new String[] {"docker/docker-compose.v1.yml", "docker/docker-compose.dev.yml"}) {
            Path p = repoFile(overlay);
            if (Files.exists(p)) {
                assertThat(Files.readString(p)).as(overlay + " must not override the unknown-model policy")
                        .doesNotContain("POINTSMAN_RESOLUTION_UNKNOWN_MODEL");
            }
        }
    }
}
