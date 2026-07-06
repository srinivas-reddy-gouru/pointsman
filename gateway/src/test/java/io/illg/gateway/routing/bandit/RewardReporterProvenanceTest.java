package io.illg.gateway.routing.bandit;

import io.illg.gateway.api.dto.Usage;
import io.illg.gateway.tenancy.PricingProperties;
import io.illg.gateway.registry.TestRegistries;
import io.illg.gateway.routing.RoutingOutcome;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * WP3 1c: the reward payload SELF-DESCRIBES its origin — (tenant, task_type, arm) split off the
 * outcome's sampling key, plus the decision provenance — so the learner records how every reward's
 * decision was made and blind-period data stays distinguishable forever.
 */
class RewardReporterProvenanceTest {

    private final PolicyClient policyClient = mock(PolicyClient.class);
    private final RewardReporter reporter = new RewardReporter(
            policyClient,
            new RewardComputer(new RewardProperties(2000L, 1.0, null, null, null)),
            TestRegistries.ofPricing(new PricingProperties(Map.of())),
            null,   // DecisionLogger (R2) — null-guarded in unit fixtures
            new RewardProperties(2000L, 1.0, null, null, null),
            java.util.Optional.empty(),
            io.illg.gateway.observability.GatewayTracing.disabled(),
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
            100, 3, 1, 1_000, 15, 1_000);

    @Test
    void uniformPriorRewardCarriesItsProvenanceAndTheServedArm() {
        RoutingOutcome outcome = new RoutingOutcome("gw-d-7", System.currentTimeMillis(),
                "anthropic:claude-haiku-4-5", BanditStrategy.NAME,
                "tenant-42:code", BanditStrategy.PROVENANCE_UNIFORM_PRIOR, null);

        reporter.reportAsync(outcome, 120L, "claude-haiku-4-5", new Usage(10, 5, 15), "stop", null);
        reporter.awaitIdle(java.time.Duration.ofSeconds(5));   // 1d: delivery rides the bounded queue

        ArgumentCaptor<PolicyRewardRequest> sent = ArgumentCaptor.forClass(PolicyRewardRequest.class);
        verify(policyClient).rewardOrThrow(sent.capture());
        PolicyRewardRequest wire = sent.getValue();
        assertThat(wire.decisionId()).isEqualTo("gw-d-7");
        assertThat(wire.tenant()).isEqualTo("tenant-42");
        assertThat(wire.taskType()).isEqualTo("code");
        assertThat(wire.arm()).isEqualTo("anthropic:claude-haiku-4-5");   // the arm that SERVED
        assertThat(wire.decisionProvenance()).isEqualTo("uniform_prior"); // …and HOW it was chosen
    }

    @Test
    void posteriorRewardIsDistinguishableOnTheSameWire() {
        RoutingOutcome outcome = new RoutingOutcome("gw-d-8", System.currentTimeMillis(),
                "openai:gpt-4o-mini", BanditStrategy.NAME,
                "tenant-42:chat", BanditStrategy.PROVENANCE_POSTERIOR, null);

        reporter.reportAsync(outcome, 80L, "gpt-4o-mini", new Usage(10, 5, 15), "stop", null);
        reporter.awaitIdle(java.time.Duration.ofSeconds(5));

        ArgumentCaptor<PolicyRewardRequest> sent = ArgumentCaptor.forClass(PolicyRewardRequest.class);
        verify(policyClient).rewardOrThrow(sent.capture());
        assertThat(sent.getValue().decisionProvenance()).isEqualTo("posterior");
    }
}
