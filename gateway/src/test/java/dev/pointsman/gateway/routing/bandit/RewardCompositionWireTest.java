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
        return reporterFor(composition, java.util.Optional.empty(),
                new RewardProperties(2000L, 1.0, null, null, null));
    }

    /** Since length-is-not-quality (2026-09-01), an unrated request under RATE has an EMPTY
     *  quality numerator and deliberately delivers nothing - so RATE fixtures that need a
     *  request-time wire to inspect carry a judge, the quality signal that exists at request
     *  time. Before the ruling, length smuggled every request past the no-quality branch and
     *  these fixtures never noticed which side their "quality" came from. */
    private RewardReporter reporterWithJudge(RewardComposition composition) {
        JudgeScorer judge = org.mockito.Mockito.mock(JudgeScorer.class);
        org.mockito.Mockito.when(judge.score(org.mockito.Mockito.anyString(),
                        org.mockito.Mockito.anyString()))
                .thenReturn(java.util.Optional.of(0.9));
        return reporterFor(composition, java.util.Optional.of(judge),
                new RewardProperties(2000L, 1.0, null,
                        new RewardProperties.Judge(true, 1.0), null, null, null));
    }

    private RewardReporter reporterFor(RewardComposition composition,
            java.util.Optional<JudgeScorer> judge, RewardProperties props) {
        return new RewardReporter(
                policyClient,
                new RewardComputer(props, composition),
                TestRegistries.ofPricing(new PricingProperties(Map.of())),
                null,
                props,
                judge,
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
        RewardReporter reporter = reporterWithJudge(RewardComposition.RATE);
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
     * M-WIRE-NO-QUALITY-DELIVERS-NO-REWARD. A request the composition cannot score (no usage at all, so no quality
     * component was observed) delivers NO REWARD and increments its own counter: not a zero - which would punish the arm
     * for a missing signal - and not a neutral 0.5, which would invent an observation. Under the default shape the same
     * request still scores, on latency alone: the difference is the ruling, not an accident.
     *
     * <p>ts2 (accountable-learning contract, 17 Oct 2026) changes what travels, not that ruling: the completion is sent
     * with its immutable CONTEXT and a placeholder reward the learner never applies - it is recorded unapplied
     * ({@code awaiting_quality}) - because a later rating must be divided by THIS request's consumption, and before ts2
     * that consumption was lost and the rating composed against an invented instant, free cycle (audit A2c). A legacy
     * (ts1) key still delivers nothing at all.
     */
    @Test
    void M_WIRE_NO_QUALITY_DELIVERS_NO_REWARD_ONLY_ITS_CONTEXT_andIsCounted() {
        RewardReporter reporter = reporterFor(RewardComposition.RATE);
        reporter.reportAsync(outcome("gw-rc-3", RewardComposition.RATE), 900L, "gpt-4o-mini",
                null, null, null);   // no Usage => no length component => no numerator
        reporter.awaitIdle(java.time.Duration.ofSeconds(5));

        PolicyRewardRequest wire = captureOne();
        assertThat(wire.learningSemantics()).isEqualTo("ts2");
        assertThat(wire.reward()).as("a placeholder the learner refuses to apply, never a score").isZero();
        PolicyRewardRequest.RewardContextDto context = wire.rewardContext();
        assertThat(context.composition()).isEqualTo("rate");
        assertThat(context.latencyMs()).isEqualTo(900L);
        assertThat(context.components()).containsOnlyKeys(RewardProperties.LATENCY);   // nothing on the quality side
        assertThat(context.costUsd()).as("no usage: the cost is unknown, not zero").isNull();
        assertThat(wire.costUsd()).isNull();
        assertThat(meters.counter("gateway.bandit.rewards.no_quality_signal").count())
                .isEqualTo(1.0);
    }

    @Test
    void M_WIRE_NO_QUALITY_UNDER_A_LEGACY_KEY_STILL_DELIVERS_NOTHING() {
        RewardReporter reporter = reporterFor(RewardComposition.RATE);
        reporter.reportAsync(new RoutingOutcome("gw-rc-3b", System.currentTimeMillis(), "openai:gpt-4o-mini",
                BanditStrategy.NAME, "tenant-42:chat|rc=rate", BanditStrategy.PROVENANCE_POSTERIOR, null),
                900L, "gpt-4o-mini", null, null, null);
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
        RewardReporter reporter = reporterWithJudge(RewardComposition.RATE);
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

    // -- the idle-knob watch: a high preference with no feedback says so, once ------------

    private RewardReporter reporterAtPreference(double pref) {
        return reporterFor(RewardComposition.ADDITIVE, java.util.Optional.empty(),
                new RewardProperties(2000L, 1.0, null, null, null, pref, null));
    }

    private double idleKnobCount() {
        var c = meters.find("pointsman.bandit.quality_signal.idle_knob").counter();
        return c == null ? 0.0 : c.count();
    }

    private void driveUnrated(RewardReporter reporter, int n, String prefix) {
        // Batched under the test reporter's queue capacity (100) - a full queue DROPS, and a
        // watch fed by dropped events would prove nothing.
        for (int i = 0; i < n; i++) {
            reporter.reportAsync(outcome(prefix + i, RewardComposition.ADDITIVE), 900L,
                    "gpt-4o-mini", new Usage(10, 5, 15), "stop", null);
            if (i % 50 == 49) {
                reporter.awaitIdle(java.time.Duration.ofSeconds(10));
            }
        }
        reporter.awaitIdle(java.time.Duration.ofSeconds(10));
    }

    /** Window full of unrated traffic under a high preference: exactly one WARN transition,
     *  the gauge at zero - and MORE unrated traffic does not warn again (state-change-loud,
     *  the billing-exhaustion precedent). */
    @Test
    void anIdleHighPreferenceWarnsOncePerTransition() {
        RewardReporter reporter = reporterAtPreference(0.9);
        driveUnrated(reporter, 200, "gw-ik-");
        assertThat(idleKnobCount()).isEqualTo(1.0);
        assertThat(meters.find("pointsman.bandit.quality_signal.rated_fraction")
                .tag("task", "chat").gauge().value()).isEqualTo(0.0);

        driveUnrated(reporter, 100, "gw-ik2-");
        assertThat(idleKnobCount()).as("once per transition, not per event").isEqualTo(1.0);
    }

    /** A rating heals the condition and re-arms the watch: the next full unrated window is a
     *  NEW transition and warns again. */
    @Test
    void aRatingHealsAndReArmsTheWatch() {
        UUID owner = UUID.fromString("00000000-0000-0000-0000-0000000000bb");
        RewardReporter reporter = reporterAtPreference(0.9);
        driveUnrated(reporter, 200, "gw-ih-");
        assertThat(idleKnobCount()).isEqualTo(1.0);

        reporter.reportAsync(outcome("gw-ih-rated", RewardComposition.ADDITIVE), 900L,
                "gpt-4o-mini", new Usage(10, 5, 15), "stop", owner);
        reporter.reportFeedback("gw-ih-rated", 1.0, owner);
        reporter.awaitIdle(java.time.Duration.ofSeconds(10));
        assertThat(meters.find("pointsman.bandit.quality_signal.rated_fraction")
                .tag("task", "chat").gauge().value()).isGreaterThan(0.0);

        driveUnrated(reporter, 200, "gw-ih2-");
        assertThat(idleKnobCount()).as("healed then idle again: a new transition").isEqualTo(2.0);
    }

    /** At the cost-leaning default the knob is not claiming quality matters most, so an
     *  unrated window is the expected state and never warns. And a part-filled window never
     *  warns either - the watch speaks only from a full window's evidence. */
    @Test
    void theWatchIsSilentAtLowPreferenceAndOnPartialWindows() {
        driveUnrated(reporterAtPreference(0.3), 250, "gw-is-");
        assertThat(idleKnobCount()).isEqualTo(0.0);

        driveUnrated(reporterAtPreference(0.9), 150, "gw-ip-");
        assertThat(idleKnobCount()).as("150 of 200 is not evidence yet").isEqualTo(0.0);
    }
}
