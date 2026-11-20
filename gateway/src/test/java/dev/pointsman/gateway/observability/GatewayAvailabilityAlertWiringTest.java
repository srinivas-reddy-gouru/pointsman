package dev.pointsman.gateway.observability;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The gateway-availability alarm WIRING proof, in the shape of {@link InvariantAlertWiringTest}: the rendered
 * group alerts on the gateway scrape job that the shipped Prometheus configurations actually define, and it does
 * not depend on any optional component. The 9 Oct 2026 live probe stopped a Jev-OFF gateway and nothing fired,
 * because the only target-down rule (JevTargetDown) is scoped to Jev deployments by design. The duration is pinned
 * by {@code JevAlertRulesRenderedTest}; what the expressions DO (for, recovery, disappearance, Jev on and off) is
 * proven by promtool in {@code docker/grafana/alert-rules.test.yml}.
 */
class GatewayAvailabilityAlertWiringTest {

    private static Path repoFile(String relative) {
        Path fromModule = Path.of(relative);
        return Files.exists(fromModule) ? fromModule : Path.of("..").resolve(relative);
    }

    private static String block() throws IOException {
        String rules = Files.readString(repoFile("docker/grafana/alert-rules.yml"));
        int begin = rules.indexOf("  # gateway-availability-rules:begin");
        assertThat(begin).as("alert-rules.yml carries the gateway-availability block").isPositive();
        return rules.substring(begin, rules.indexOf("  # gateway-availability-rules:end"));
    }

    @Test
    void theGroupAlertsOnAFailedAndOnAVanishedGatewayTargetIndependentlyOfOptionalComponents() throws IOException {
        String block = block();
        assertThat(block).contains("name: gateway-availability", "alert: GatewayTargetDown", "alert: GatewayTargetAbsent");
        assertThat(block).contains("expr: up{job=\"gateway\"} == 0\n", "expr: absent(up{job=\"gateway\"})\n");
        assertThat(block).contains("severity: critical", "runbook: \"docs/operating-notes.md#gateway-target-alerts\"");
        // no optional component may gate or be paged by this group: Jev, the learner, tracing
        assertThat(block).doesNotContain("pointsman_jev", "policy-service", "tempo", "otel");
    }

    @Test
    void everyShippedPrometheusThatLoadsTheRulesScrapesTheGatewayJob() throws IOException {
        // The deployment assumption GatewayTargetAbsent states: the rule file is for a Prometheus whose job
        // "gateway" is expected. Rename the job here without the rules and GatewayTargetAbsent fires forever
        // while GatewayTargetDown can never fire - this reddens instead.
        for (String config : new String[]{"docker/grafana/prometheus.yml", "load-test/recovery-alerts/prometheus.yml"}) {
            String yml = Files.readString(repoFile(config));
            assertThat(yml).as(config).contains("alert-rules.yml").contains("job_name: 'gateway'");
        }
    }
}
