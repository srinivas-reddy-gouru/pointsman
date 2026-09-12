package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.tenancy.PricingProperties;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.RoutingOutcome;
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
 * R6 (September 2026 review, F02): every reward the gateway sends is an EVENT with an identity
 * the learner can deduplicate on - {@code decision_id} + {@code signal_kind} + {@code revision}.
 * These pin the gateway's half: a completion observation, a failure and a rating of the same
 * decision carry three different signal kinds (so the learner does not read the rating as a
 * duplicate of the observation), and a rating re-submitted later carries a revision no lower
 * than the first, so the learner can replace rather than count twice.
 */
class RewardEventIdentityWireTest {

    private final PolicyClient policyClient = mock(PolicyClient.class);

    private RewardReporter reporter() {
        RewardProperties props = new RewardProperties(2000L, 1.0, null, null, null);
        return new RewardReporter(
                policyClient,
                new RewardComputer(props, RewardComposition.ADDITIVE),
                TestRegistries.ofPricing(new PricingProperties(Map.of())),
                null,
                props,
                java.util.Optional.empty(),
                dev.pointsman.gateway.observability.GatewayTracing.disabled(),
                new SimpleMeterRegistry(),
                100, 3, 1, 1_000, 15, 1_000);
    }

    private static RoutingOutcome outcome(String decisionId) {
        return new RoutingOutcome(decisionId, System.currentTimeMillis(),
                "openai:gpt-4o-mini", BanditStrategy.NAME,
                SamplingKey.compose("tenant-42", "chat", RewardComposition.ADDITIVE),
                BanditStrategy.PROVENANCE_POSTERIOR, null);
    }

    private List<PolicyRewardRequest> sent(int atLeast) {
        ArgumentCaptor<PolicyRewardRequest> captor = ArgumentCaptor.forClass(PolicyRewardRequest.class);
        verify(policyClient, org.mockito.Mockito.atLeast(atLeast)).rewardOrThrow(captor.capture());
        return captor.getAllValues();
    }

    @Test
    @DisplayName("M-EVENT-SIGNAL-KINDS: the observation, the failure and the rating of one "
            + "decision are three signal kinds, not three posts of one identity")
    void oneDecisionsThreeSignalsAreThreeKinds() {
        UUID owner = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
        RewardReporter reporter = reporter();
        reporter.reportAsync(outcome("gw-ev-1"), 900L, "gpt-4o-mini", new Usage(10, 5, 15), "stop", owner);
        reporter.reportFailure(outcome("gw-ev-1"));
        reporter.reportFeedback("gw-ev-1", 1.0, owner);
        reporter.awaitIdle(java.time.Duration.ofSeconds(5));

        List<PolicyRewardRequest> wire = sent(3);
        assertThat(wire).allMatch(w -> "gw-ev-1".equals(w.decisionId()));
        assertThat(wire.stream().map(PolicyRewardRequest::signalKind).toList())
                .containsExactlyInAnyOrder(PolicyRewardRequest.SIGNAL_COMPLETION,
                        PolicyRewardRequest.SIGNAL_FAILURE, PolicyRewardRequest.SIGNAL_FEEDBACK);
        assertThat(wire.stream().filter(w -> !PolicyRewardRequest.SIGNAL_FEEDBACK.equals(w.signalKind())))
                .as("the request-time observation and the failure are revision 0")
                .allMatch(w -> w.revision() == 0L);
    }

    @Test
    @DisplayName("M-RATING-IS-A-REVISION: a rating re-submitted for the same decision carries a "
            + "revision no lower than the first, so the learner replaces rather than counts twice")
    void aResubmittedRatingIsALaterRevision() throws Exception {
        UUID owner = UUID.fromString("00000000-0000-0000-0000-0000000000bb");
        RewardReporter reporter = reporter();
        reporter.reportAsync(outcome("gw-ev-2"), 900L, "gpt-4o-mini", new Usage(10, 5, 15), "stop", owner);
        assertThat(reporter.reportFeedback("gw-ev-2", 1.0, owner)).isTrue();
        Thread.sleep(2);   // a revision is the submission clock, comparable across instances
        assertThat(reporter.reportFeedback("gw-ev-2", 0.0, owner))
                .as("the memo is NOT invalidated by a rating: a change of mind must still correlate")
                .isTrue();
        reporter.awaitIdle(java.time.Duration.ofSeconds(5));

        List<PolicyRewardRequest> ratings = sent(3).stream()
                .filter(w -> PolicyRewardRequest.SIGNAL_FEEDBACK.equals(w.signalKind())).toList();
        assertThat(ratings).hasSize(2);
        assertThat(ratings.get(0).revision()).isPositive();
        assertThat(ratings.get(1).revision()).isGreaterThan(ratings.get(0).revision());
    }
}
