package dev.pointsman.gateway.observability;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Jev alarm WIRING proof, in the shape of {@link InvariantAlertWiringTest}: the rendered rules
 * and the provisioned dashboard reference the Prometheus names the code actually emits, every rule
 * is evaluated per instance, and Prometheus loads the file. The NUMBERS are not asserted here: they
 * live in {@code docker/grafana/alert-policy.env}, the rendering is pinned by
 * {@code JevAlertRulesRenderedTest}, and what the expressions DO is proven by promtool's unit tests
 * ({@code docker/grafana/alert-rules.test.yml}, run by {@code scripts/alert-rules-test.sh}).
 */
class JevAlertWiringTest {

    /** Micrometer names in the code -> the Prometheus series the rules and panels must reference. */
    private static final List<String> SERIES = List.of(
            "pointsman_jev_invocations_total",   // pointsman.jev.invocations{outcome,reason}
            "pointsman_jev_decisions_total",     // pointsman.jev.decisions{reason}
            "pointsman_jev_selection_total",     // pointsman.jev.selection{effect}
            "pointsman_jev_calls_total",         // pointsman.jev.calls
            "pointsman_jev_enabled",             // gauge
            "pointsman_jev_duration_seconds",    // timer
            "pointsman_jev_input_tokens_total",  // counter
            "pointsman_jev_usage_unverified_total",
            "pointsman_jev_confidence");         // distribution summary

    private static Path repoFile(String relative) {
        Path fromModule = Path.of(relative);
        return Files.exists(fromModule) ? fromModule : Path.of("..").resolve(relative);
    }

    @Test
    void theRulesTargetTheEmittedSeriesPerInstanceAndNeverCountAbstentionsOrHints() throws IOException {
        String rules = Files.readString(repoFile("docker/grafana/alert-rules.yml"));
        assertThat(rules).contains("name: jev-classifier");
        assertThat(rules).contains("alert: JevDependencyFailing", "alert: JevAdmissionRefusing",
                "alert: JevTargetDown", "alert: JevInstrumentationInconsistent");
        assertThat(rules).contains("pointsman_jev_invocations_total{outcome=\"failed\"}");
        assertThat(rules).contains("pointsman_jev_invocations_total{outcome=\"refused\"}");
        assertThat(rules).contains("pointsman_jev_calls_total[", "up{job=\"gateway\"} == 0");
        // per instance, or a healthy replica dilutes a broken one (review F1)
        assertThat(rules).contains("sum by (instance)", "and on (instance)", "unless on (instance)");
        // scoped to the Jev block: the gateway-availability group uses absent() on purpose (GatewayTargetAbsent);
        // a Jev rule must not - an absent Jev series is an idle or disabled feature, not an alert
        String jev = rules.substring(rules.indexOf("  # jev-rules:begin"), rules.indexOf("  # jev-rules:end"));
        assertThat(jev).doesNotContain("and on() ", "absent(");
        // the numerators are failures and refusals ONLY - never abstentions, skips or hints
        assertThat(rules).doesNotContain("outcome=\"abstained\"", "outcome=\"skipped\"", "reason=\"hint\"");
        assertThat(Files.readString(repoFile("docker/grafana/prometheus.yml"))).contains("rule_files").contains("alert-rules.yml");
    }

    @Test
    void theProvisionedDashboardChartsEverySeriesTheStrategyEmits() throws IOException {
        String dashboard = Files.readString(
                repoFile("docker/grafana/provisioning/dashboards/jev-dashboard.json"));
        for (String series : SERIES) {
            assertThat(dashboard).as(series).contains(series);
        }
        // the population split the how-to promises: invocations by outcome, decisions by reason,
        // whether a decision moved off the first candidate, and the idle state kept apart from health
        assertThat(dashboard).contains("by (outcome)", "by (reason)", "by (effect)", "Idle");
    }
}
