package dev.pointsman.gateway.observability;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S8 (REQ-S8-02) — the Gate-2 alarm WIRING proof. The gateway emits the Micrometer counter
 * {@code gateway.invariant_breach} (asserted by {@code GateTwoInvariantTest}); the Prometheus scrape
 * exposes it as {@code gateway_invariant_breach_total}. This test pins the other end of that wire: the
 * committed alert rule and the dashboard both reference that exact Prometheus name. Rename the metric in
 * the code without updating the alert and this reddens — the alert would otherwise go silently dead.
 *
 * <p>No infrastructure is booted: it reads the committed {@code docker/grafana} config as text. The paths
 * are resolved up from the module dir so it runs the same from the repo root or the {@code gateway/} module.
 */
class InvariantAlertWiringTest {

    /** Micrometer counter name in the code → the Prometheus series the alert/dashboard must reference. */
    private static final String PROM_METRIC = "gateway_invariant_breach_total";

    private static Path repoFile(String relative) {
        Path fromModule = Path.of(relative);
        return Files.exists(fromModule) ? fromModule : Path.of("..").resolve(relative);
    }

    @Test
    void prometheusAlertRuleFiresOnTheInvariantBreachMetric() throws IOException {
        String rules = Files.readString(repoFile("docker/grafana/alert-rules.yml"));
        assertThat(rules)
                .as("the alert rule targets the metric the code actually emits")
                .contains(PROM_METRIC);
        assertThat(rules).contains("alert: GatewayInvariantBreach");
        // prometheus.yml must load the rule file, or the rule never evaluates.
        assertThat(Files.readString(repoFile("docker/grafana/prometheus.yml")))
                .as("prometheus loads the alert-rules file")
                .contains("rule_files").contains("alert-rules.yml");
    }

    @Test
    void dashboardPanelChartsTheInvariantBreachMetric() throws IOException {
        String dashboard = Files.readString(
                repoFile("docker/grafana/provisioning/dashboards/invariant-dashboard.json"));
        assertThat(dashboard)
                .as("the invariant dashboard panel charts the breach metric")
                .contains(PROM_METRIC);
    }
}
