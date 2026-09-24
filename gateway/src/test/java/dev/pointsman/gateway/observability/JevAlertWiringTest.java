package dev.pointsman.gateway.observability;

import dev.pointsman.gateway.routing.jev.JevAlertCriteria;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Jev alarm WIRING proof, in the shape of {@link InvariantAlertWiringTest}: the committed rules
 * and the provisioned dashboard reference the Prometheus names the code actually emits, and the
 * rule literals are the numbers {@link JevAlertCriteria#SHIPPED} declares. No infrastructure is
 * booted; the files are read as text.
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
    void theThreeAlertsTargetTheEmittedSeriesWithTheDeclaredNumbers() throws IOException {
        String rules = Files.readString(repoFile("docker/grafana/alert-rules.yml"));
        JevAlertCriteria c = JevAlertCriteria.SHIPPED;
        assertThat(rules).contains("name: jev-classifier");
        assertThat(rules).contains("alert: JevDependencyFailing", "alert: JevAdmissionRefusing", "alert: JevTelemetryMissing");
        assertThat(rules).contains("pointsman_jev_invocations_total{outcome=\"failed\"}");
        assertThat(rules).contains("pointsman_jev_invocations_total{outcome=\"refused\"}");
        assertThat(rules).contains("pointsman_jev_calls_total[" + c.windowLabel() + "]");
        assertThat(rules).contains("pointsman_jev_invocations_total[" + c.windowLabel() + "]");
        assertThat(rules).contains(">= " + c.minimumAttempts());
        assertThat(rules).contains("> " + c.failedRatio());
        assertThat(rules).contains("> " + c.refusedRatio());
        assertThat(rules).contains("absent(pointsman_jev_decisions_total)");
        assertThat(rules).contains("max(pointsman_jev_enabled) == 1");
        assertThat(rules).contains("for: " + c.telemetryAbsentLabel());
        // the numerators are failures and refusals ONLY - never abstentions, skips or hints
        assertThat(rules).doesNotContain("outcome=\"abstained\"", "outcome=\"skipped\"", "reason=\"hint\"");
        assertThat(Files.readString(repoFile("docker/grafana/prometheus.yml"))).contains("rule_files").contains("alert-rules.yml");
    }

    @Test
    void theProvisionedDashboardChartsEverySeriesTheStrategyEmits() throws IOException {
        String dashboard = Files.readString(repoFile("docker/grafana/provisioning/dashboards/jev-dashboard.json"));
        for (String series : SERIES) {
            assertThat(dashboard).as(series).contains(series);
        }
        // the population split the how-to promises: invocations by outcome, decisions by reason,
        // and whether a decision moved off the first candidate
        assertThat(dashboard).contains("by (outcome)", "by (reason)", "by (effect)");
    }
}
