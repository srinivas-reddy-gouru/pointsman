package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.tenancy.PricingProperties;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.RoutingOutcome;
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
            dev.pointsman.gateway.observability.GatewayTracing.disabled(),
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
    void feedbackCarriesTheExplicitWeightAndTheRequestRewardCarriesNone() {
        // The whole point of the weight travelling: an explicit rating arrives too late to be
        // composed with latency and length, so it must carry on the wire the weight it would
        // have had in the composition. Without it the two events are equal and a fast,
        // well-formed, CONFIDENTLY WRONG arm pins at exactly 0.5 forever.
        RoutingOutcome outcome = new RoutingOutcome("gw-d-9", System.currentTimeMillis(),
                "openai:gpt-4o-mini", BanditStrategy.NAME,
                "tenant-42:chat", BanditStrategy.PROVENANCE_POSTERIOR, null);
        reporter.reportAsync(outcome, 80L, "gpt-4o-mini", new Usage(10, 5, 15), "stop",
                java.util.UUID.fromString("00000000-0000-0000-0000-0000000000aa"));
        reporter.reportFeedback("gw-d-9", 0.0,
                java.util.UUID.fromString("00000000-0000-0000-0000-0000000000aa"));
        reporter.awaitIdle(java.time.Duration.ofSeconds(5));

        ArgumentCaptor<PolicyRewardRequest> sent = ArgumentCaptor.forClass(PolicyRewardRequest.class);
        verify(policyClient, org.mockito.Mockito.atLeast(2)).rewardOrThrow(sent.capture());

        PolicyRewardRequest request = sent.getAllValues().stream()
                .filter(w -> w.qualityScore() == null).findFirst().orElseThrow();
        PolicyRewardRequest feedback = sent.getAllValues().stream()
                .filter(w -> w.qualityScore() != null).findFirst().orElseThrow();

        assertThat(request.weight())
                .as("the request-time reward IS the composition - it carries no extra weight")
                .isEqualTo(1.0);
        assertThat(feedback.weight())
                .as("the late rating carries the preference-derived weight p/(1-p) - at the "
                        + "0.3 default, 3/7 - or the knob is dead on the path where quality "
                        + "actually arrives")
                .isCloseTo(0.3 / 0.7, org.assertj.core.data.Offset.offset(1e-9));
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
