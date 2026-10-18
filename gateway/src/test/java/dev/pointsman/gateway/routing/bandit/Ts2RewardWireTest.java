package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.observability.GatewayTracing;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.RoutingOutcome;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The ts2 reward wire (accountable-learning contract, 17 Oct 2026, sections 3 and 4): what each event kind carries, and
 * what it never invents. A failure is one observation of THE arm that failed with no measurement made up for it; a rating
 * is a correction with no weight, no latency and no cost, timed by the decision it rates (memo or signed envelope, never
 * the caller); a retraction is its own operation; a legacy ts1 decision keeps its weighted meaning; and a completion's
 * cost is the request's own, at its admitted prices, or absent with a reason - never a zero bill.
 */
class Ts2RewardWireTest {

    static final UUID OWNER = UUID.randomUUID();
    static final long DECIDED_AT = 1_700_000_000_000L;
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final PolicyClient client = mock(PolicyClient.class);
    RewardReporter reporter;

    @AfterEach
    void stop() {
        if (reporter != null) {
            reporter.stop();
        }
    }

    static RegistrySnapshot.ModelEntry model(String id, String in, String out) {
        return new RegistrySnapshot.ModelEntry("v", id, in == null ? null : new BigDecimal(in),
                out == null ? null : new BigDecimal(out), 128_000, null, Map.of(), null, null, List.of(), null, null,
                null, null, null, null, null, null, null);
    }

    static RegistrySnapshot prices(RegistrySnapshot.ModelEntry... entries) {
        Map<String, RegistrySnapshot.ModelEntry> m = new HashMap<>();
        for (var e : entries) {
            m.put(e.modelId(), e);
        }
        return new RegistrySnapshot(1, m, Map.of(), Map.of(), Map.of());
    }

    RewardReporter reporter(RegistrySnapshot live, double preference) {
        ModelRegistry registry = mock(ModelRegistry.class);
        when(registry.snapshot()).thenReturn(live);
        RewardProperties props = new RewardProperties(2000L, 1.0, null, null, null, preference, null);
        reporter = new RewardReporter(client, new RewardComputer(props), registry, null, props, Optional.empty(),
                GatewayTracing.disabled(), meters, 100, 1, 1, 1000, 15, 1000);
        return reporter;
    }

    static RoutingOutcome outcome(String decision, String arm, List<String> candidates) {
        return new RoutingOutcome(decision, DECIDED_AT, arm, "bandit", SamplingKey.compose("t", "chat", null),
                "posterior", candidates);
    }

    List<PolicyRewardRequest> sent() {
        reporter.awaitIdle(Duration.ofSeconds(5));
        ArgumentCaptor<PolicyRewardRequest> cap = ArgumentCaptor.forClass(PolicyRewardRequest.class);
        verify(client, atLeastOnce()).rewardOrThrow(cap.capture());
        return cap.getAllValues();
    }

    PolicyRewardRequest only(String decision, String kind) {
        return sent().stream().filter(q -> decision.equals(q.decisionId()) && kind.equals(q.signalKind()))
                .reduce((a, b) -> { throw new AssertionError("two " + kind + " events for " + decision); })
                .orElseThrow();
    }

    @Test
    void aFailureIsOneObservationOfThatArmWithNothingInvented() {
        RewardReporter r = reporter(prices(model("m", "0.001", "0.002")), 0.3);
        r.reportFailure(outcome("f", "v:m", null));
        PolicyRewardRequest q = only("f", PolicyRewardRequest.SIGNAL_FAILURE);
        assertThat(q.learningSemantics()).isEqualTo("ts2");
        assertThat(q.arm()).isEqualTo("v:m");
        assertThat(q.reward()).isZero();
        assertThat(q.latencyMs()).as("no latency was measured for a failure").isNull();
        assertThat(q.costUsd()).as("no bill is invented for a failure").isNull();
        assertThat(q.weight()).isEqualTo(1.0);
        assertThat(q.decisionAtMs()).isEqualTo(DECIDED_AT);
        assertThat(q.rewardContext()).isNull();
    }

    @Test
    void aRatingIsACorrectionWithNoWeightNoLatencyNoCostTimedByItsDecision() {
        RewardReporter r = reporter(prices(model("m", "0.001", "0.002")), 0.9);   // p/(1-p) = 9 under ts1
        r.reportAsync(outcome("d", "v:m", null), 120, "m", new Usage(100, 50, 150), "stop", OWNER);
        r.awaitIdle(Duration.ofSeconds(5));
        assertThat(r.reportFeedback("d", 1.0, OWNER, 3L)).isTrue();
        PolicyRewardRequest q = only("d", PolicyRewardRequest.SIGNAL_FEEDBACK);
        assertThat(q.weight()).as("one decision is one unit at every preference").isEqualTo(1.0);
        assertThat(q.latencyMs()).isNull();
        assertThat(q.costUsd()).isNull();
        assertThat(q.qualityScore()).isEqualTo(1.0);
        assertThat(q.revision()).isEqualTo(3L);
        assertThat(q.decisionAtMs()).as("the memo's decision time, not the rating's arrival").isEqualTo(DECIDED_AT);
        assertThat(q.retract()).isNull();
    }

    @Test
    void aRatingCorrelatedByTheSignedEnvelopeIsTimedByItsDecisionNotItsSeal() {
        RewardReporter decider = reporter(prices(model("m", "0.001", "0.002")), 0.3);
        DecisionEnvelopeSeal seal = new DecisionEnvelopeSeal("ts2-wire-test-pepper", 15);
        decider.setEnvelopeSeal(seal);
        String envelope = decider.sealDecision(outcome("e", "v:m", null), OWNER).orElseThrow();
        DecisionEnvelope opened = seal.open(envelope, OWNER).envelope();
        assertThat(opened.decisionAtMs()).isEqualTo(DECIDED_AT);
        assertThat(opened.issuedAtMs()).as("the seal time only bounds validity").isGreaterThan(DECIDED_AT);
        assertThat(decider.reportFeedback(envelope, 0.0, OWNER, 1L)).as("the memo missed: the envelope correlates")
                .isTrue();
        PolicyRewardRequest q = only("e", PolicyRewardRequest.SIGNAL_FEEDBACK);
        assertThat(q.decisionAtMs()).as("the signed decision time, the one the memo would send").isEqualTo(DECIDED_AT);
        assertThat(q.learningSemantics()).isEqualTo("ts2");
        assertThat(q.latencyMs()).isNull();
    }

    /**
     * Gateway review (17 Oct 2026): the decision time is part of a ts2 rating's identity at the learner. A retry that
     * reached another instance (or outlived the memo) sent the SEAL time, so the learner saw the same identity with
     * another payload - a 409 conflict, not the duplicate it was. Both routes now send the same request.
     */
    @Test
    void theMemoRouteAndTheEnvelopeRouteSendTheSameRating() {
        DecisionEnvelopeSeal seal = new DecisionEnvelopeSeal("ts2-wire-test-pepper", 15);
        RewardReporter decider = reporter(prices(model("m", "0.001", "0.002")), 0.3);
        decider.setEnvelopeSeal(seal);
        RoutingOutcome o = outcome("same", "v:m", null);
        String envelope = decider.sealDecision(o, OWNER).orElseThrow();
        decider.reportAsync(o, 120, "m", new Usage(100, 50, 150), "stop", OWNER);
        decider.awaitIdle(Duration.ofSeconds(5));
        assertThat(decider.reportFeedback(envelope, 1.0, OWNER, 1L)).as("memo route").isTrue();
        PolicyRewardRequest viaMemo = only("same", PolicyRewardRequest.SIGNAL_FEEDBACK);
        decider.stop();
        org.mockito.Mockito.clearInvocations(client);

        RewardReporter other = reporter(prices(model("m", "0.001", "0.002")), 0.3);   // another instance: no memo
        other.setEnvelopeSeal(seal);
        assertThat(other.reportFeedback(envelope, 1.0, OWNER, 1L)).as("envelope route").isTrue();
        PolicyRewardRequest viaEnvelope = only("same", PolicyRewardRequest.SIGNAL_FEEDBACK);
        assertThat(viaEnvelope.decisionAtMs()).isEqualTo(viaMemo.decisionAtMs()).isEqualTo(DECIDED_AT);
        assertThat(viaEnvelope).usingRecursiveComparison().isEqualTo(viaMemo);
    }

    @Test
    void aV2EnvelopeStillOpensWithItsSealTimeStandingInForTheDecisionTime() {
        DecisionEnvelopeSeal seal = new DecisionEnvelopeSeal("ts2-wire-test-pepper", 15);
        long now = System.currentTimeMillis();
        DecisionEnvelope v3 = new DecisionEnvelope("old", "t:chat|ls=ts2", "v:m", "posterior", null, null, false, now);
        String wire = seal.seal(v3, OWNER).orElseThrow();
        String payload = new String(DecisionEnvelope.payloadOf(wire).orElseThrow(), java.nio.charset.StandardCharsets.UTF_8);
        // the 12-field v2 form of the same facts, signed the way a pre-v3 instance signed it
        String v2Payload = "v2" + payload.substring(2, payload.lastIndexOf('\n'));
        String v2 = seal.sealPayload("v2", v2Payload.getBytes(java.nio.charset.StandardCharsets.UTF_8), OWNER);
        DecisionEnvelopeSeal.Opened opened = seal.open(v2, OWNER);
        assertThat(opened.ok()).isTrue();
        assertThat(opened.envelope().decisionAtMs()).isEqualTo(now);
    }

    @Test
    void aDecisionWhoseRatingHorizonOutrunsTheLearnersWindowIsCounted() {
        RewardReporter r = reporter(prices(model("m", "0.001", "0.002")), 0.3);
        when(client.lastHistory()).thenReturn(Optional.of(new PolicyClient.LearnerHistory(
                7_200_000L, 300_000L, 900_000L, 0L, 0L, 1_000L, 0.0)));
        r.reportAsync(new RoutingOutcome("recent", System.currentTimeMillis() - 1_000, "v:m", "bandit",
                SamplingKey.compose("t", "chat", null), "posterior", null), 120, "m", new Usage(100, 50, 150), "stop", OWNER);
        assertThat(meters.find("gateway.bandit.feedback.horizon_beyond_window").counter())
                .as("one second plus a 15-minute memory fits a two-hour window").isNull();
        // a request that ran for two hours: its rating may arrive two hours and fifteen minutes after its decision
        r.reportAsync(new RoutingOutcome("long", System.currentTimeMillis() - 7_200_000L, "v:m", "bandit",
                SamplingKey.compose("t", "chat", null), "posterior", null), 7_200_000L, "m", new Usage(100, 50, 150),
                "stop", OWNER);
        assertThat(meters.find("gateway.bandit.feedback.horizon_beyond_window").counter().count()).isEqualTo(1.0);
    }

    @Test
    void aRetractionClearsTheRatingFromTheDecisionLog() {
        dev.pointsman.gateway.routing.DecisionLogger log = org.mockito.Mockito.mock(dev.pointsman.gateway.routing.DecisionLogger.class);
        ModelRegistry registry = mock(ModelRegistry.class);
        when(registry.snapshot()).thenReturn(prices(model("m", "0.001", "0.002")));
        RewardProperties props = new RewardProperties(2000L, 1.0, null, null, null, 0.3, null);
        reporter = new RewardReporter(client, new RewardComputer(props), registry, log, props, Optional.empty(),
                GatewayTracing.disabled(), meters, 100, 1, 1, 1000, 15, 1000);
        reporter.reportAsync(outcome("d", "v:m", null), 120, "m", new Usage(100, 50, 150), "stop", OWNER);
        reporter.awaitIdle(Duration.ofSeconds(5));
        assertThat(reporter.reportFeedback("d", 1.0, OWNER, 1L)).isTrue();
        assertThat(reporter.reportFeedback("d", 0.0, OWNER, 2L, true)).isTrue();
        reporter.awaitIdle(Duration.ofSeconds(5));
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(log);
        // F4: each operation reaches the projection WITH its revision, so the database can order them
        order.verify(log).projectFeedback("d", 1.0, 1L, false);
        order.verify(log).projectFeedback("d", null, 2L, true);
        org.mockito.Mockito.verify(log, org.mockito.Mockito.times(2)).projectFeedback(org.mockito.ArgumentMatchers.eq("d"),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyBoolean());
    }

    @Test
    void aRetractionIsItsOwnOperationAndNeverAScore() {
        RewardReporter r = reporter(prices(model("m", "0.001", "0.002")), 0.3);
        r.reportAsync(outcome("d", "v:m", null), 120, "m", new Usage(100, 50, 150), "stop", OWNER);
        r.awaitIdle(Duration.ofSeconds(5));
        assertThat(r.reportFeedback("d", 1.0, OWNER, 2L, true)).isTrue();
        PolicyRewardRequest q = only("d", PolicyRewardRequest.SIGNAL_FEEDBACK);
        assertThat(q.retract()).isTrue();
        assertThat(q.qualityScore()).as("a retraction carries no score").isNull();
        assertThat(RewardReporter.observedReward(q)).as("and feeds no reward stream").isNull();
        assertThat(meters.find("gateway.bandit.reward.observed").summary().count())
                .as("only the completion's reward was observed").isEqualTo(1L);
    }

    @Test
    void aLegacyDecisionKeepsItsWeightedMeaningAndCannotBeRetracted() {
        RewardReporter r = reporter(prices(model("m", "0.001", "0.002")), 0.9);
        RoutingOutcome legacy = new RoutingOutcome("old", DECIDED_AT, "v:m", "bandit", "t:chat", "posterior", null);
        r.reportAsync(legacy, 120, "m", new Usage(100, 50, 150), "stop", OWNER);
        r.awaitIdle(Duration.ofSeconds(5));
        assertThat(r.reportFeedback("old", 0.0, OWNER, 1L)).isTrue();
        PolicyRewardRequest q = only("old", PolicyRewardRequest.SIGNAL_FEEDBACK);
        assertThat(q.learningSemantics()).isNull();
        assertThat(q.weight()).isCloseTo(9.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(r.reportFeedback("old", 0.0, OWNER, 2L, true)).as("ts1 has no retraction").isFalse();
    }

    @Test
    void usageThatCannotPriceTheRequestLeavesTheCostUnknownWithItsReason() {
        RewardReporter r = reporter(prices(model("m", "0.001", "0.002"), model("n", "0.003", "0.006")), 0.3);
        List<String> both = List.of("v:m", "v:n");
        Map<String, Usage> cases = new java.util.LinkedHashMap<>();
        cases.put("no_usage", null);
        cases.put("estimated_usage", new Usage(100, 50, 150, null, null, null, true));
        cases.put("invalid_usage", new Usage(100, -5, 95));
        cases.put("invalid_usage ", new Usage(1000, 50, 1050, 100, 100, 100));   // 300 != 1000
        int i = 0;
        for (Map.Entry<String, Usage> c : cases.entrySet()) {
            r.reportAsync(outcome("u" + i++, "v:m", both), 120, "m", c.getValue(), "stop", OWNER);
        }
        r.awaitIdle(Duration.ofSeconds(5));
        i = 0;
        for (String reason : cases.keySet()) {
            PolicyRewardRequest q = only("u" + i++, PolicyRewardRequest.SIGNAL_COMPLETION);
            assertThat(q.costUsd()).as(reason).isNull();
            assertThat(q.rewardContext().costUsd()).as(reason).isNull();
            assertThat(q.rewardContext().costAbsentReason()).isEqualTo(reason.trim());
            assertThat(q.rewardContext().priceClass()).as("the PRICE is still known").isEqualTo("declared");
            assertThat(q.rewardContext().components()).as(reason)
                    .doesNotContainKeys(RewardProperties.COST, RewardProperties.LENGTH);
        }
    }

    @Test
    void aFreeModelIsCheapAndAnUnknownOneIsNeitherCheapNorDear() {
        RewardReporter r = reporter(prices(model("free", "0", "0"), model("unknown", null, null),
                model("dear", "0.01", "0.03")), 0.3);
        r.reportAsync(outcome("free", "v:free", List.of("v:free", "v:dear")), 120, "free",
                new Usage(100, 50, 150), "stop", OWNER);
        r.reportAsync(outcome("unknown", "v:unknown", List.of("v:unknown", "v:dear")), 120, "unknown",
                new Usage(100, 50, 150), "stop", OWNER);
        PolicyRewardRequest free = only("free", PolicyRewardRequest.SIGNAL_COMPLETION);
        PolicyRewardRequest unknown = only("unknown", PolicyRewardRequest.SIGNAL_COMPLETION);
        assertThat(free.rewardContext().priceClass()).isEqualTo("free");
        assertThat(free.costUsd()).as("declared zero is a price").isEqualTo(0.0);
        assertThat(free.rewardContext().components()).containsEntry(RewardProperties.COST, 1.0);
        assertThat(unknown.rewardContext().priceClass()).isEqualTo("unknown");
        assertThat(unknown.costUsd()).isNull();
        assertThat(unknown.rewardContext().costAbsentReason()).isEqualTo("unknown_price");
        assertThat(unknown.rewardContext().components()).doesNotContainKey(RewardProperties.COST);
    }

    @Test
    void anUnpricedAlternativeIsNotOnTheTableAtAnyPrice() {
        RewardReporter r = reporter(prices(model("m", "0.001", "0.002"), model("unknown", null, null)), 0.3);
        // before 17 Oct 2026 the unknown alternative priced as 0, making m the DEAREST arm (cost score 0)
        r.reportAsync(outcome("d", "v:m", List.of("v:m", "v:unknown")), 120, "m", new Usage(100, 50, 150), "stop",
                OWNER);
        PolicyRewardRequest q = only("d", PolicyRewardRequest.SIGNAL_COMPLETION);
        assertThat(q.rewardContext().components()).doesNotContainKey(RewardProperties.COST);
        assertThat(q.rewardContext().costAbsentReason()).isEqualTo("no_alternatives");
        assertThat(q.costUsd()).isEqualTo(0.0002);
    }

    @Test
    void theContextFreezesThePreferenceWeightsAndServedDeployment() {
        RewardReporter r = reporter(prices(model("m", "0.001", "0.002"), model("n", "0.003", "0.006")), 0.75);
        r.reportAsync(outcome("d", "v:m", List.of("v:m", "v:n")), 3000, "m", new Usage(100, 50, 150), "stop", OWNER);
        PolicyRewardRequest q = only("d", PolicyRewardRequest.SIGNAL_COMPLETION);
        PolicyRewardRequest.RewardContextDto c = q.rewardContext();
        assertThat(c.composition()).isEqualTo("additive");
        assertThat(c.qualityPreference()).isEqualTo(0.75);
        assertThat(c.weights()).containsOnlyKeys("latency", "length", "cost", "explicit", "judge");
        assertThat(c.latencyMs()).isEqualTo(3000L);
        assertThat(c.latencyTargetMs()).isEqualTo(2000L);
        assertThat(c.servedProvider()).isEqualTo("v");
        assertThat(c.servedModel()).isEqualTo("m");
        assertThat(c.components()).doesNotContainKey(RewardProperties.EXPLICIT);
        assertThat(q.latencyMs()).isEqualTo(c.latencyMs());
        assertThat(q.costUsd()).isEqualTo(c.costUsd());
        assertThat(q.decisionAtMs()).isEqualTo(DECIDED_AT);
    }
}
