package dev.pointsman.gateway.config;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M-UNDISCOVERABLE-SETTING: every {@code @Value} key has a line in
 * {@code docker/.env.example}.
 *
 * <p>The defect this makes impossible. Fifty-four of this gateway's hundred-odd settings appeared
 * in no shipped yaml and in no compose passthrough; their only default was a Java literal. Spring
 * would have honoured an environment override for every one of them, which is irrelevant to an
 * operator who has no way to learn the key exists. Among them was
 * {@code pointsman.retention.usage-events-days}, which governs when the billing ledger deletes
 * records - a setting somebody with a ninety-day retention obligation has to be able to find
 * without reading Java. Configurability is a property of the documentation surface, not of the
 * binding mechanism.
 *
 * <p>Enumerating the settings once fixes it once. Asserting the enumeration stays complete is what
 * keeps it fixed, because the failure mode is not a wrong line - it is a missing one, added by
 * someone who had no reason to think of a file in another directory. Under this rule, forgetting
 * fails the build.
 *
 * <p><b>Scope: {@code @Value} keys only.</b> A {@code @ConfigurationProperties} type binds whole
 * maps and nested structures ({@code pointsman.routing.groups.*}, {@code pointsman.pricing.*})
 * whose members are not a fixed list, so a completeness rule over them would assert something
 * false. Those types are documented in application.yml, where their shape is visible.
 *
 * <p><b>Accepted spellings.</b> Spring's relaxed binding (uppercase, dots and dashes to
 * underscores) is the default, but a key whose yaml value is an indirection - {@code api-key:
 * ${OPENAI_API_KEY:}} - is really set through that variable, and naming the relaxed form in the
 * template would be worse advice. Both are accepted, and the indirection map is read from the yaml
 * rather than hand-listed, so it cannot go stale.
 */
class EnvExampleCoverageTest {

    /** A placeholder's key: lowercase dotted, stopping at ':' or '}'. */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([a-z][a-z0-9.\\-]*)");
    /** A line in .env.example declaring a name, commented (a default) or not (needs a value). */
    private static final Pattern DECLARATION = Pattern.compile("^\\s*#?\\s*([A-Z][A-Z0-9_]*)=", Pattern.MULTILINE);

    private static final Path SOURCES = Path.of("src", "main", "java");
    private static final Path ENV_EXAMPLE = Path.of("..", "docker", ".env.example");

    private static Set<String> declaredNames;
    private static Map<String, String> yamlIndirections;

    @BeforeAll
    static void readTheTemplateAndTheYaml() throws IOException {
        assertThat(ENV_EXAMPLE).exists();
        String template = Files.readString(ENV_EXAMPLE);
        declaredNames = new TreeSet<>();
        Matcher m = DECLARATION.matcher(template);
        while (m.find()) {
            declaredNames.add(m.group(1));
        }
        yamlIndirections = new TreeMap<>();
        for (String yaml : new String[] {"application.yml", "routing.yml"}) {
            Path p = Path.of("src", "main", "resources", yaml);
            if (Files.exists(p)) {
                for (Object doc : new Yaml().loadAll(Files.readString(p))) {
                    collectIndirections("", doc, yamlIndirections);
                }
            }
        }
    }

    @Test
    @DisplayName("M-UNDISCOVERABLE-SETTING: every @Value key is named in docker/.env.example")
    void everyValueKeyIsDiscoverable() throws IOException {
        Map<String, Path> keys = valueKeys();
        assertThat(keys).as("the scan found @Value keys at all").hasSizeGreaterThan(50);

        Map<String, String> undocumented = new LinkedHashMap<>();
        for (var e : keys.entrySet()) {
            String relaxed = relaxed(e.getKey());
            String viaYaml = yamlIndirections.get(e.getKey());
            if (!declaredNames.contains(relaxed)
                    && (viaYaml == null || !declaredNames.contains(viaYaml))) {
                undocumented.put(e.getKey(), relaxed + "   (declared in " + e.getValue() + ")");
            }
        }
        assertThat(undocumented).as(
                "these settings exist and nobody can find them. Add a line to docker/.env.example "
                + "for each: the variable name, the shipped default commented out, and one line "
                + "saying what it does. A setting an operator cannot discover is not configurable, "
                + "whatever the binding mechanism permits").isEmpty();
    }

    /** Every key inside a {@code @Value} annotation across the main sources, with its file. */
    private static Map<String, Path> valueKeys() throws IOException {
        Map<String, Path> keys = new TreeMap<>();
        try (Stream<Path> files = Files.walk(SOURCES)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String src = Files.readString(f);
                int at = src.indexOf("@Value(");
                while (at >= 0) {
                    Matcher m = PLACEHOLDER.matcher(annotationBody(src, at + "@Value".length()));
                    while (m.find()) {
                        // A fragment ending in '.' is not a key: it is a placeholder whose tail is
                        // composed at runtime, or a javadoc reference written as
                        // "${pointsman.guardrails.rules.<name>.enabled}". Neither names a setting.
                        if (!m.group(1).endsWith(".")) {
                            keys.putIfAbsent(m.group(1), SOURCES.relativize(f));
                        }
                    }
                    at = src.indexOf("@Value(", at + 1);
                }
            }
        }
        return keys;
    }

    /** The text between the annotation's parentheses. A @Value may span lines and concatenate
     *  constants, so this balances parens rather than reading to a newline or a closing quote. */
    private static String annotationBody(String src, int openParen) {
        int depth = 0;
        boolean inString = false;
        for (int i = openParen; i < src.length(); i++) {
            char c = src.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            switch (c) {
                case '"' -> inString = true;
                case '(' -> depth++;
                case ')' -> {
                    if (--depth == 0) {
                        return src.substring(openParen + 1, i);
                    }
                }
                default -> { }
            }
        }
        return "";
    }

    /** Spring's relaxed binding for environment variables. */
    private static String relaxed(String key) {
        return key.replace('.', '_').replace('-', '_').toUpperCase(java.util.Locale.ROOT);
    }

    /** Flattens a yaml document, recording every leaf whose value reads an environment variable. */
    @SuppressWarnings("unchecked")
    private static void collectIndirections(String prefix, Object node, Map<String, String> out) {
        if (node instanceof Map<?, ?> map) {
            for (var e : map.entrySet()) {
                collectIndirections(prefix.isEmpty() ? String.valueOf(e.getKey())
                        : prefix + "." + e.getKey(), e.getValue(), out);
            }
            return;
        }
        if (node instanceof String s) {
            Matcher m = Pattern.compile("\\$\\{([A-Z][A-Z0-9_]*)").matcher(s);
            if (m.find()) {
                out.put(prefix, m.group(1));
            }
        }
    }
}
