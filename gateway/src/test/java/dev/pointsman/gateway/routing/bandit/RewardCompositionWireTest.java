package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.RoutingOutcome;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * The composition on the REWARD WIRE, end to end: the key partition is only real if the learner
 * reassembles the key the gateway sampled from. It does that from three separate fields, so this
 * pins all three - and pins that the halves stay clean, which is the whole reason the tag rides
 * its own field instead of inside one of them.
 */
class RewardCompositionWireTest {

    private final PolicyClient policyClient = mock(PolicyClient.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private RewardReporter reporterFor(RewardComposition composition) {
        RewardProperties props = new RewardProperties(2000L, 1.0, null, null, null);
        return new RewardReporter(
                policyClient,
                new RewardComputer(props, composition),
                TestRegistries.ofPricing(new PricingProperties(Map.of())),
                null,
                props,
                java.util.Optional.empty(),
                dev.pointsman.gateway.observability.GatewayTracing.disabled(),
                meters,
                100, 3, 1, 1_000, 15, 1_000);
    }

    private static RoutingOutcome outcome(String decisionId, RewardComposition composition) {
        return new RoutingOutcome(decisionId, System.currentTimeMillis(),
                "openai:gpt-4o-mini", BanditStrategy.NAME,
                SamplingKey.compose("tenant-42", "chat", composition),
                BanditStrategy.PROVENANCE_POSTERIOR, null);
    }

    private PolicyRewardRequest captureOne() {
        ArgumentCaptor<PolicyRewardRequest> sent = ArgumentCaptor.forClass(PolicyRewardRequest.class);
        verify(policyClient).rewardOrThrow(sent.capture());
        return sent.getValue();
    }

    /**
     * M-WIRE-CARRIES-COMPOSITION. Under the rate shape the reward names its composition as its own
     * field, and tenant and task_type arrive CLEAN - which is what keeps the learner's per-tenant
     * decay config and its task one-hots working. Reassembling the three gives back exactly the key
     * the gateway sampled from.
     */
    @Test
    void M_WIRE_CARRIES_COMPOSITION_asItsOwnFieldWithBothHalvesClean() {
        RewardReporter reporter = reporterFor(RewardComposition.RATE);
        reporter.reportAsync(outcome("gw-rc-1", RewardComposition.RATE), 900L, "gpt-4o-mini",
                new Usage(10, 5, 15), "stop", null);
        reporter.awaitIdle(java.time.Duration.ofSeconds(5));

        PolicyRewardRequest wire = captureOne();
        assertThat(wire.tenant()).isEqualTo("tenant-42");
        assertThat(wire.taskType()).isEqualTo("chat");
        assertThat(wire.rewardComposition()).isEqualTo("rate");
        assertThat(SamplingKey.compose(wire.tenant(), wire.taskType(), RewardComposition.RATE))
                .isEqualTo(outcome("x", RewardComposition.RATE).samplingKey());
    }

    /**
     * M-WIRE-DEFAULT-IS-EMPTY. Under the default shape the field is empty, so the learner composes
     * byte-identically to every reward it has ever received. An untouched deployment sends an
     * untouched payload.
     */
    @Test
    void M_WIRE_DEFAULT_IS_EMPTY_anUntouchedDeploymentSendsAnUntouchedPayload() {
        RewardReporter reporter = reporterFor(RewardComposition.ADDITIVE);
        reporter.reportAsync(outcome("gw-rc-2", RewardComposition.ADDITIVE), 900L, "gpt-4o-mini",
                new Usage(10, 5, 15), "stop", null);
        reporter.awaitIdle(java.time.Duration.ofSeconds(5));

        PolicyRewardRequest wire = captureOne();
        assertThat(wire.tenant()).isEqualTo("tenant-42");
        assertThat(wire.taskType()).isEqualTo("chat");
        assertThat(wire.rewardComposition()).isEmpty();
    }

    /**
     * M-WIRE-NO-QUALITY-DELIVERS-NOTHING. A request the composition cannot score (no usage at all,
     * so no quality component was observed) delivers NOTHING and increments its own counter. Not a
     * zero - which would punish the arm for a missing signal - and not a neutral 0.5, which would
     * invent an observation. Under the default shape the same request still scores, on latency
     * alone: the difference is the ruling, not an accident.
     */
    @Test
    void M_WIRE_NO_QUALITY_DELIVERS_NOTHING_andIsCounted() {
        RewardReporter reporter = reporterFor(RewardComposition.RATE);
        reporter.reportAsync(outcome("gw-rc-3", RewardComposition.RATE), 900L, "gpt-4o-mini",
                null, null, null);   // no Usage => no length component => no numerator
        reporter.awaitIdle(java.time.Duration.ofSeconds(5));

        verify(policyClient, never()).rewardOrThrow(org.mockito.ArgumentMatchers.any());
        assertThat(meters.counter("gateway.bandit.rewards.no_quality_signal").count())
                .isEqualTo(1.0);
    }

    /** The same request under the default shape IS scored - the contrast that makes the ruling visible. */
    @Test
    void M_WIRE_NO_QUALITY_STILL_SCORES_UNDER_THE_DEFAULT_SHAPE() {
        RewardReporter reporter = reporterFor(RewardComposition.ADDITIVE);
        reporter.reportAsync(outcome("gw-rc-4", RewardComposition.ADDITIVE), 900L, "gpt-4o-mini",
                null, null, null);
        reporter.awaitIdle(java.time.Duration.ofSeconds(5));

        assertThat(captureOne().reward()).isEqualTo(1.0);
        assertThat(meters.counter("gateway.bandit.rewards.no_quality_signal").count())
                .isEqualTo(0.0);
    }

    /**
     * M-WIRE-FAILURE-FLOOR-CARRIES-COMPOSITION. The hard-failure floor still flows under the rate
     * shape, and lands on the rate-tagged key rather than leaking into the additive posterior.
     */
    @Test
    void M_WIRE_FAILURE_FLOOR_CARRIES_COMPOSITION() {
        RewardReporter reporter = reporterFor(RewardComposition.RATE);
        reporter.reportFailure(outcome("gw-rc-5", RewardComposition.RATE));
        reporter.awaitIdle(java.time.Duration.ofSeconds(5));

        PolicyRewardRequest wire = captureOne();
        assertThat(wire.reward()).isEqualTo(0.0);
        assertThat(wire.rewardComposition()).isEqualTo("rate");
        assertThat(wire.taskType()).isEqualTo("chat");
    }

    /**
     * M-WIRE-FEEDBACK-CARRIES-COMPOSITION. Late feedback correlates through the remembered decision
     * and must land on the SAME partition the request-time reward did - otherwise a rating would
     * update the additive posterior for a decision the rate posterior made.
     */
    @Test
    void M_WIRE_FEEDBACK_CARRIES_COMPOSITION() {
        UUID owner = UUID.fromString("00000000-0000-0000-0000-0000000000aa");
        RewardReporter reporter = reporterFor(RewardComposition.RATE);
        reporter.reportAsync(outcome("gw-rc-6", RewardComposition.RATE), 900L, "gpt-4o-mini",
                new Usage(10, 5, 15), "stop", owner);
        reporter.reportFeedback("gw-rc-6", 0.0, owner);
        reporter.awaitIdle(java.time.Duration.ofSeconds(5));

        ArgumentCaptor<PolicyRewardRequest> sent = ArgumentCaptor.forClass(PolicyRewardRequest.class);
        verify(policyClient, org.mockito.Mockito.atLeast(2)).rewardOrThrow(sent.capture());
        PolicyRewardRequest feedback = sent.getAllValues().stream()
                .filter(w -> w.qualityScore() != null).findFirst().orElseThrow();

        assertThat(feedback.rewardComposition()).isEqualTo("rate");
        assertThat(feedback.tenant()).isEqualTo("tenant-42");
        assertThat(feedback.taskType()).isEqualTo("chat");
    }
}
