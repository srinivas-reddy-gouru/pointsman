package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.RoutingOutcome;
import dev.pointsman.gateway.routing.strategy.DecisionContext;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * F03, the capture half (September 2026 review): feedback and failure events carried no context,
 * so a LinTS group learned nothing from ratings or provider failures, and the completion event's
 * context was rebuilt from the provider's prompt count rather than the estimate the arm was
 * sampled with. Inverted from policy_probes.late_feedback_lints_unchanged on the gateway side:
 * every event kind of a decision carries the SAME decision-time context. Deliberately NOT
 * asserted: what the learner does with it on a rating or a failure (R7, unruled) - a feedback
 * event still leaves log_prompt_length absent so the learner's handling is unchanged.
 */
class RewardContextWireTest {

    private final PolicyClient policyClient = mock(PolicyClient.class);

    private RewardReporter reporter() {
        RewardProperties props = new RewardProperties(2000L, 1.0, null, null, null);
        return new RewardReporter(policyClient, new RewardComputer(props, RewardComposition.ADDITIVE),
                TestRegistries.ofPricing(new PricingProperties(Map.of())), null, props,
                java.util.Optional.empty(), dev.pointsman.gateway.observability.GatewayTracing.disabled(),
                new SimpleMeterRegistry(), 100, 3, 1, 1_000, 15, 1_000);
    }

    private static final DecisionContext CONTEXT = DecisionContext.of("chat", 100);   // ln(100)

    private static RoutingOutcome outcome(String decisionId) {
        return new RoutingOutcome(decisionId, System.currentTimeMillis(), "openai:gpt-4o-mini",
                BanditStrategy.NAME, SamplingKey.compose("tenant-42", "chat", RewardComposition.ADDITIVE),
                BanditStrategy.PROVENANCE_POSTERIOR, null, CONTEXT);
    }

    @Test
    @DisplayName("the completion, the failure and the rating all carry the context the decision was made with")
    void everyEventKindCarriesTheDecisionTimeContext() {
        UUID owner = UUID.fromString("00000000-0000-0000-0000-0000000000cc");
        RewardReporter reporter = reporter();
        // the provider counted 10 prompt tokens: an OUTCOME, not the context (ln 10 != ln 100)
        reporter.reportAsync(outcome("ctx-1"), 900L, "gpt-4o-mini", new Usage(10, 5, 15), "stop", owner);
        reporter.reportFailure(outcome("ctx-1"));
        assertThat(reporter.reportFeedback("ctx-1", 1.0, owner)).isTrue();
        reporter.awaitIdle(java.time.Duration.ofSeconds(5));

        ArgumentCaptor<PolicyRewardRequest> captor = ArgumentCaptor.forClass(PolicyRewardRequest.class);
        verify(policyClient, org.mockito.Mockito.times(3)).rewardOrThrow(captor.capture());
        List<PolicyRewardRequest> wire = captor.getAllValues();
        assertThat(wire).hasSize(3);
        for (PolicyRewardRequest w : wire) {
            assertThat(w.decisionContext()).as(w.signalKind() + " carries the context").isNotNull();
            assertThat(w.decisionContext().schema()).isEqualTo(DecisionContext.SCHEMA);
            assertThat(w.decisionContext().taskType()).isEqualTo("chat");
            assertThat(w.decisionContext().logPromptLength()).isEqualTo(Math.log(100));
        }
        PolicyRewardRequest completion = wire.stream()
                .filter(w -> PolicyRewardRequest.SIGNAL_COMPLETION.equals(w.signalKind())).findFirst().orElseThrow();
        assertThat(completion.logPromptLength())
                .as("the learner's LinTS update reads the DECISION-TIME estimate, not the provider's count")
                .isEqualTo(Math.log(100));
        assertThat(wire.stream().filter(w -> !PolicyRewardRequest.SIGNAL_COMPLETION.equals(w.signalKind())))
                .as("a rating and a failure carry the context but leave log_prompt_length absent: "
                        + "the learner's handling of them is unchanged until R7 is ruled")
                .allMatch(w -> w.logPromptLength() == null);
    }

    @Test
    @DisplayName("a pre-F03 outcome without a context still reports the provider's count, as before")
    void anOutcomeWithoutContextFallsBackToTheProviderCount() {
        RewardReporter reporter = reporter();
        RoutingOutcome legacy = new RoutingOutcome("ctx-2", System.currentTimeMillis(), "openai:gpt-4o-mini",
                BanditStrategy.NAME, SamplingKey.compose("tenant-42", "chat", RewardComposition.ADDITIVE),
                BanditStrategy.PROVENANCE_POSTERIOR, null);
        reporter.reportAsync(legacy, 900L, "gpt-4o-mini", new Usage(10, 5, 15), "stop",
                UUID.fromString("00000000-0000-0000-0000-0000000000dd"));
        reporter.awaitIdle(java.time.Duration.ofSeconds(5));
        ArgumentCaptor<PolicyRewardRequest> captor = ArgumentCaptor.forClass(PolicyRewardRequest.class);
        verify(policyClient).rewardOrThrow(captor.capture());
        assertThat(captor.getValue().decisionContext()).isNull();
        assertThat(captor.getValue().logPromptLength()).isEqualTo(Math.log(10));
    }
}
