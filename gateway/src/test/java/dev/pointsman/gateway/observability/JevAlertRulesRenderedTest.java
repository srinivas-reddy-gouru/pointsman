package dev.pointsman.gateway.observability;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M-ALERT-RULES-RENDERED: the committed Jev alert group IS {@code alert-policy.env} rendered through
 * {@code alert-rules.jev.tmpl.yml} - never a second copy of the numbers maintained by hand.
 *
 * <p>The review finding (F3): the windows, volumes and ratios lived as Java constants duplicated in
 * YAML literals, so changing an operator's alert policy meant editing source and the assertions that
 * mirrored it. Now the policy file is the one source, {@code scripts/render-alert-rules.sh} renders
 * it at deployment time, and this test renders it the same way and refuses a drift - the discipline
 * {@code ConfigReferenceTest} applies to the configuration page.
 */
class JevAlertRulesRenderedTest {

    private static final String BEGIN = "  # jev-rules:begin (rendered from alert-policy.env by scripts/render-alert-rules.sh; do not edit by hand)";
    private static final String END = "  # jev-rules:end";
    private static final Pattern DURATION = Pattern.compile("^[0-9]+[smhd]$");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Z_]+)}");

    private static Path repoFile(String relative) {
        Path fromModule = Path.of(relative);
        return Files.exists(fromModule) ? fromModule : Path.of("..").resolve(relative);
    }

    static Map<String, String> policy() throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        for (String line : Files.readAllLines(repoFile("docker/grafana/alert-policy.env"))) {
            String t = line.strip();
            if (t.isEmpty() || t.startsWith("#")) continue;
            int eq = t.indexOf('=');
            out.put(t.substring(0, eq).strip(), t.substring(eq + 1).strip());
        }
        return out;
    }

    @Test
    @DisplayName("the policy values are well-formed: Prometheus durations, ratios in (0,1], a positive event floor")
    void thePolicyIsValid() throws IOException {
        Map<String, String> p = policy();
        for (String k : new String[]{"JEV_ALERT_WINDOW", "JEV_ALERT_FOR", "JEV_TARGET_DOWN_FOR", "JEV_INSTRUMENTATION_FOR"}) {
            assertThat(p.get(k)).as(k).matches(DURATION);
        }
        for (String k : new String[]{"JEV_ALERT_FAILED_RATIO", "JEV_ALERT_REFUSED_RATIO"}) {
            double v = Double.parseDouble(p.get(k));
            assertThat(v).as(k).isGreaterThan(0).isLessThanOrEqualTo(1);
        }
        assertThat(Integer.parseInt(p.get("JEV_ALERT_MIN_EVENTS"))).isPositive();
    }

    @Test
    @DisplayName("M-ALERT-RULES-RENDERED: the committed block equals the template rendered with the committed policy")
    void theCommittedBlockIsTheRenderedTemplate() throws IOException {
        Map<String, String> p = policy();
        String template = Files.readString(repoFile("docker/grafana/alert-rules.jev.tmpl.yml"));
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder rendered = new StringBuilder();
        while (m.find()) {
            assertThat(p).as("template names " + m.group(1) + " which the policy defines").containsKey(m.group(1));
            m.appendReplacement(rendered, Matcher.quoteReplacement(p.get(m.group(1))));
        }
        m.appendTail(rendered);
        String expected = BEGIN + "\n" + rendered.toString().stripTrailing() + "\n" + END + "\n";
        String rules = Files.readString(repoFile("docker/grafana/alert-rules.yml"));
        int begin = rules.indexOf(BEGIN);
        assertThat(begin).as("alert-rules.yml carries the rendered jev block").isPositive();
        String committed = rules.substring(begin, rules.indexOf(END) + END.length() + 1);
        assertThat(committed)
                .as("docker/grafana/alert-rules.yml is stale relative to alert-policy.env. Regenerate with: scripts/render-alert-rules.sh")
                .isEqualTo(expected);
        assertThat(committed).doesNotContain("${");
    }

    @Test
    @DisplayName("every policy key is used by the template, so a renamed key cannot linger unused")
    void everyPolicyKeyIsUsed() throws IOException {
        String template = Files.readString(repoFile("docker/grafana/alert-rules.jev.tmpl.yml"));
        for (String key : policy().keySet()) {
            assertThat(template).as(key).contains("${" + key + "}");
        }
    }
}
