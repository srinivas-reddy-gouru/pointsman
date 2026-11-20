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
 * {@code alert-rules.jev.tmpl.yml}, and the committed gateway-availability group (GatewayTargetDown,
 * GatewayTargetAbsent) IS the same policy rendered through {@code alert-rules.gateway.tmpl.yml} - never a
 * second copy of the numbers maintained by hand. A changed {@code GATEWAY_TARGET_DOWN_FOR} that was not
 * re-rendered reddens here exactly as a changed Jev value does.
 *
 * <p>The review finding (F3): the windows, volumes and ratios lived as Java constants duplicated in
 * YAML literals, so changing an operator's alert policy meant editing source and the assertions that
 * mirrored it. Now the policy file is the one source, {@code scripts/render-alert-rules.sh} renders
 * it at deployment time, and this test renders it the same way and refuses a drift - the discipline
 * {@code ConfigReferenceTest} applies to the configuration page.
 */
class JevAlertRulesRenderedTest {

    private static final String MARK = " (rendered from alert-policy.env by scripts/render-alert-rules.sh; do not edit by hand)";
    private static final String BEGIN = "  # jev-rules:begin" + MARK;
    private static final String END = "  # jev-rules:end";
    private static final String JEV_TEMPLATE = "docker/grafana/alert-rules.jev.tmpl.yml";
    private static final String GATEWAY_BEGIN = "  # gateway-availability-rules:begin" + MARK;
    private static final String GATEWAY_END = "  # gateway-availability-rules:end";
    private static final String GATEWAY_TEMPLATE = "docker/grafana/alert-rules.gateway.tmpl.yml";
    private static final String MEMORY_BEGIN = "  # gateway-memory-rules:begin" + MARK;
    private static final String MEMORY_END = "  # gateway-memory-rules:end";
    private static final String MEMORY_TEMPLATE = "docker/grafana/alert-rules.memory.tmpl.yml";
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
        for (String k : new String[]{"GATEWAY_TARGET_DOWN_FOR", "JEV_ALERT_WINDOW", "JEV_ALERT_FOR", "JEV_TARGET_DOWN_FOR", "JEV_INSTRUMENTATION_FOR",
                "GATEWAY_MEMORY_FOR", "GATEWAY_MEMORY_UNOBSERVABLE_FOR"}) {
            assertThat(p.get(k)).as(k).matches(DURATION);
        }
        for (String k : new String[]{"JEV_ALERT_FAILED_RATIO", "JEV_ALERT_REFUSED_RATIO", "GATEWAY_MEMORY_RATIO"}) {
            double v = Double.parseDouble(p.get(k));
            assertThat(v).as(k).isGreaterThan(0).isLessThanOrEqualTo(1);
        }
        assertThat(Integer.parseInt(p.get("JEV_ALERT_MIN_EVENTS"))).isPositive();
    }

    /** The template rendered with {@code policy} and wrapped in its markers, as scripts/render-alert-rules.sh writes it. */
    private static String render(String templatePath, String begin, String end, Map<String, String> policy) throws IOException {
        String template = Files.readString(repoFile(templatePath));
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder rendered = new StringBuilder();
        while (m.find()) {
            assertThat(policy).as("template names " + m.group(1) + " which the policy defines").containsKey(m.group(1));
            m.appendReplacement(rendered, Matcher.quoteReplacement(policy.get(m.group(1))));
        }
        m.appendTail(rendered);
        return begin + "\n" + rendered.toString().stripTrailing() + "\n" + end + "\n";
    }

    private static String committed(String begin, String end) throws IOException {
        String rules = Files.readString(repoFile("docker/grafana/alert-rules.yml"));
        int start = rules.indexOf(begin);
        assertThat(start).as("alert-rules.yml carries the rendered block " + begin.strip()).isPositive();
        return rules.substring(start, rules.indexOf(end) + end.length() + 1);
    }

    @Test
    @DisplayName("M-ALERT-RULES-RENDERED: the committed block equals the template rendered with the committed policy")
    void theCommittedBlockIsTheRenderedTemplate() throws IOException {
        String committed = committed(BEGIN, END);
        assertThat(committed)
                .as("docker/grafana/alert-rules.yml is stale relative to alert-policy.env. Regenerate with: scripts/render-alert-rules.sh")
                .isEqualTo(render(JEV_TEMPLATE, BEGIN, END, policy()));
        assertThat(committed).doesNotContain("${");
    }

    @Test
    @DisplayName("M-ALERT-RULES-RENDERED: the committed gateway-availability block equals its template rendered with the committed policy")
    void theCommittedGatewayAvailabilityBlockIsTheRenderedTemplate() throws IOException {
        String committed = committed(GATEWAY_BEGIN, GATEWAY_END);
        assertThat(committed)
                .as("docker/grafana/alert-rules.yml is stale relative to alert-policy.env. Regenerate with: scripts/render-alert-rules.sh")
                .isEqualTo(render(GATEWAY_TEMPLATE, GATEWAY_BEGIN, GATEWAY_END, policy()));
        assertThat(committed).doesNotContain("${");
        assertThat(committed).contains("for: " + policy().get("GATEWAY_TARGET_DOWN_FOR"));
    }

    @Test
    @DisplayName("the gateway-availability durations really come from GATEWAY_TARGET_DOWN_FOR: a different value renders a different block")
    void theGatewayDurationIsReadFromThePolicy() throws IOException {
        Map<String, String> changed = new LinkedHashMap<>(policy());
        changed.put("GATEWAY_TARGET_DOWN_FOR", "5m".equals(changed.get("GATEWAY_TARGET_DOWN_FOR")) ? "7m" : "5m");
        String rendered = render(GATEWAY_TEMPLATE, GATEWAY_BEGIN, GATEWAY_END, changed);
        assertThat(rendered).isNotEqualTo(committed(GATEWAY_BEGIN, GATEWAY_END));
        // both rules take the one duration: a target that fails and a job that vanishes wait equally long
        assertThat(rendered.split("for: " + changed.get("GATEWAY_TARGET_DOWN_FOR") + "\n", -1)).hasSize(3);
    }

    @Test
    @DisplayName("the committed gateway-memory group IS the rendered template, and its ratio and durations come from the policy")
    void theCommittedMemoryBlockIsTheRenderedTemplate() throws IOException {
        Map<String, String> p = policy();
        String committed = committed(MEMORY_BEGIN, MEMORY_END);
        assertThat(committed).isEqualTo(render(MEMORY_TEMPLATE, MEMORY_BEGIN, MEMORY_END, p));
        assertThat(committed).contains("> " + p.get("GATEWAY_MEMORY_RATIO") + " and on(instance, job)")
                .contains("for: " + p.get("GATEWAY_MEMORY_FOR") + "\n").contains("for: " + p.get("GATEWAY_MEMORY_UNOBSERVABLE_FOR") + "\n");
        Map<String, String> changed = new LinkedHashMap<>(p);
        changed.put("GATEWAY_MEMORY_RATIO", "0.70");
        assertThat(render(MEMORY_TEMPLATE, MEMORY_BEGIN, MEMORY_END, changed)).isNotEqualTo(committed).contains("> 0.70 and");
    }

    @Test
    @DisplayName("every policy key is used by a template, so a renamed key cannot linger unused")
    void everyPolicyKeyIsUsed() throws IOException {
        String templates = Files.readString(repoFile(JEV_TEMPLATE)) + Files.readString(repoFile(GATEWAY_TEMPLATE))
                + Files.readString(repoFile(MEMORY_TEMPLATE));
        for (String key : policy().keySet()) {
            assertThat(templates).as(key).contains("${" + key + "}");
        }
    }
}
