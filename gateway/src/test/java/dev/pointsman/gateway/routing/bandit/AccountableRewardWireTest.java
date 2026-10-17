package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.observability.GatewayTracing;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.DecisionLogger;
import dev.pointsman.gateway.routing.RoutingOutcome;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The learner's reward wire (audit of 17 October 2026, items A2c and A3): what the gateway tells the learner about a
 * served request must be the request's own facts - priced as admitted, cache-aware, with an unknown price unknown and
 * a late rating unable to erase what the request consumed.
 */
class AccountableRewardWireTest {

    static final UUID OWNER = UUID.randomUUID();
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    RewardReporter reporter;

    @AfterEach
    void stop() {
        if (reporter != null) {
            reporter.stop();
        }
    }

    static RegistrySnapshot.ModelEntry model(String id, String in, String out, String cacheRead, String cacheWrite) {
        return new RegistrySnapshot.ModelEntry("vendor", id, in == null ? null : new BigDecimal(in),
                out == null ? null : new BigDecimal(out), 128_000, null, Map.of(), null, null, List.of(), null, null,
                null, null, null, cacheRead == null ? null : new BigDecimal(cacheRead),
                cacheWrite == null ? null : new BigDecimal(cacheWrite), null, null);
    }

    static RegistrySnapshot snapshot(long version, RegistrySnapshot.ModelEntry... entries) {
        Map<String, RegistrySnapshot.ModelEntry> m = new java.util.HashMap<>();
        for (var e : entries) {
            m.put(e.modelId(), e);
        }
        return new RegistrySnapshot(version, m, Map.of(), Map.of(), Map.of());
    }

    RewardReporter reporter(PolicyClient client, ModelRegistry registry, RewardComposition composition,
                            DecisionLogger log) {
        RewardProperties props = new RewardProperties(2000L, 1.0, null, null, null);
        reporter = new RewardReporter(client, new RewardComputer(props, composition), registry, log, props,
                Optional.empty(), GatewayTracing.disabled(), meters, 100, 1, 1, 1000, 15, 1000);
        return reporter;
    }

    static RoutingOutcome outcome(String decision, String arm, List<String> candidates, RewardComposition c) {
        return new RoutingOutcome(decision, System.currentTimeMillis(), arm, "bandit",
                SamplingKey.compose("t", "chat", c), "posterior", candidates);
    }

    @Test
    void a2c_aLateRatingUnderRateDoesNotErase_theConsumptionOfTheRequestItRates() {
        PolicyClient client = mock(PolicyClient.class);
        ModelRegistry registry = mock(ModelRegistry.class);
        when(registry.snapshot()).thenReturn(snapshot(1, model("m", "0.001", "0.002", null, null)));
        RewardReporter r = reporter(client, registry, RewardComposition.RATE, null);
        for (long latency : new long[] {100, 10_000}) {
            String id = "latency-" + latency;
            r.reportAsync(outcome(id, "vendor:m", null, RewardComposition.RATE), latency, "m",
                    new Usage(100, 100, 200), "stop", OWNER);
            r.awaitIdle(Duration.ofSeconds(5));
            r.reportFeedback(id, 1.0, OWNER);
            r.awaitIdle(Duration.ofSeconds(5));
        }
        ArgumentCaptor<PolicyRewardRequest> cap = ArgumentCaptor.forClass(PolicyRewardRequest.class);
        verify(client, atLeastOnce()).rewardOrThrow(cap.capture());
        for (PolicyRewardRequest q : cap.getAllValues()) {
            if (PolicyRewardRequest.SIGNAL_FEEDBACK.equals(q.signalKind())) {
                // the audit's reproduction: both late ratings arrived as latency 0, cost 0 - a fabricated, free, instant
                // service cycle. The rating must leave the original consumption to the decision it revises.
                assertThat((Object) q.latencyMs()).as("a rating invented a zero latency for " + q.decisionId())
                        .isNotEqualTo(0L);
                assertThat((Object) q.costUsd()).as("a rating invented a zero cost for " + q.decisionId())
                        .isNotEqualTo(0.0);
            }
        }
    }

    @Test
    void a3_aQueuedRewardKeepsThePricesTheRequestWasAdmittedWith() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        List<PolicyRewardRequest> sent = new CopyOnWriteArrayList<>();
        PolicyClient client = mock(PolicyClient.class);
        doAnswer(inv -> {
            PolicyRewardRequest q = inv.getArgument(0);
            if ("hold".equals(q.decisionId())) {
                release.await(5, TimeUnit.SECONDS);
            }
            sent.add(q);
            return null;
        }).when(client).rewardOrThrow(any());
        AtomicReference<RegistrySnapshot> live = new AtomicReference<>(snapshot(1, model("m", "0.001", "0.002", null, null)));
        // regression 1 also changes OWNERSHIP while the reward waits: the observation names the deployment that served
        ModelRegistry registry = mock(ModelRegistry.class);
        when(registry.snapshot()).thenAnswer(inv -> live.get());
        RewardReporter r = reporter(client, registry, RewardComposition.ADDITIVE, null);
        r.reportAsync(outcome("hold", "vendor:m", null, RewardComposition.ADDITIVE), 100, "m", new Usage(1000, 1000, 2000),
                "stop", OWNER);
        r.reportAsync(outcome("queued", "vendor:m", null, RewardComposition.ADDITIVE), 100, "m",
                new Usage(1000, 1000, 2000), "stop", OWNER);
        // the model is repriced (ten times dearer) and handed to another provider while the reward waits in the queue
        live.set(snapshot(2, new RegistrySnapshot.ModelEntry("other-vendor", "m", new BigDecimal("0.01"),
                new BigDecimal("0.02"), 128_000, null, Map.of(), null, null, List.of(), null, null, null, null, null,
                null, null, null, null)));
        release.countDown();
        r.awaitIdle(Duration.ofSeconds(5));
        PolicyRewardRequest queued = sent.stream().filter(q -> "queued".equals(q.decisionId())).findFirst().orElseThrow();
        assertThat(queued.costUsd()).as("priced at the admitted rates: 1000 x 0.001 + 1000 x 0.002 per 1k")
                .isEqualTo(0.003);
        assertThat(queued.rewardContext().costUsd()).isEqualTo(0.003);
        assertThat(queued.rewardContext().servedProvider()).as("the arm that served, not the new owner")
                .isEqualTo("vendor");
        assertThat(queued.rewardContext().priceClass()).isEqualTo("declared");
    }

    @Test
    void a3_cacheReadTokensArePricedAtTheCacheRate() {
        PolicyClient client = mock(PolicyClient.class);
        ModelRegistry registry = mock(ModelRegistry.class);
        when(registry.snapshot()).thenReturn(snapshot(1, model("m", "0.001", "0.002", "0.0001", "0.00125")));
        RewardReporter r = reporter(client, registry, RewardComposition.ADDITIVE, null);
        // 1000 prompt tokens, 800 of them read from cache: (200 x 0.001 + 800 x 0.0001 + 100 x 0.002) / 1000
        r.reportAsync(outcome("cached", "vendor:m", null, RewardComposition.ADDITIVE), 100, "m",
                new Usage(1000, 100, 1100, 200, 800, 0), "stop", OWNER);
        r.awaitIdle(Duration.ofSeconds(5));
        ArgumentCaptor<PolicyRewardRequest> cap = ArgumentCaptor.forClass(PolicyRewardRequest.class);
        verify(client).rewardOrThrow(cap.capture());
        assertThat(cap.getValue().costUsd()).isEqualTo(0.00048);
    }

    /**
     * Regression 2: the cost the learner is told is EXACTLY the request's pricing evidence - the ledger's own function
     * ({@link dev.pointsman.gateway.tenancy.UsageCosts}) at the same admitted prices - for a cached and an ordinary
     * request alike. Two implementations of one bill would drift; this pins them to one.
     */
    @Test
    void a3_theLearnersCostReconcilesWithTheLedgersPricingForCachedAndOrdinaryUsage() {
        PolicyClient client = mock(PolicyClient.class);
        ModelRegistry registry = mock(ModelRegistry.class);
        RegistrySnapshot prices = snapshot(1, model("m", "0.001", "0.002", "0.0001", "0.00125"));
        when(registry.snapshot()).thenReturn(prices);
        RewardReporter r = reporter(client, registry, RewardComposition.ADDITIVE, null);
        Map<String, Usage> usages = Map.of("cached", new Usage(1000, 100, 1100, 200, 800, 0),
                "ordinary", new Usage(1000, 100, 1100), "written", new Usage(1000, 100, 1100, 200, 0, 800));
        usages.forEach((id, u) -> r.reportAsync(outcome(id, "vendor:m", null, RewardComposition.ADDITIVE), 100, "m", u,
                "stop", OWNER, prices));
        r.awaitIdle(Duration.ofSeconds(5));
        ArgumentCaptor<PolicyRewardRequest> cap = ArgumentCaptor.forClass(PolicyRewardRequest.class);
        verify(client, atLeastOnce()).rewardOrThrow(cap.capture());
        for (PolicyRewardRequest q : cap.getAllValues()) {
            BigDecimal ledger = dev.pointsman.gateway.tenancy.UsageCosts.cost(prices, "m", usages.get(q.decisionId()),
                    BigDecimal.ZERO);
            assertThat(q.costUsd()).as(q.decisionId()).isEqualTo(ledger.doubleValue());
        }
        assertThat(cap.getAllValues()).hasSize(3);
    }

    @Test
    void a3_aRequestThatWroteTheCacheContributesNoCostComponent() {
        PolicyClient client = mock(PolicyClient.class);
        DecisionLogger log = mock(DecisionLogger.class);
        ModelRegistry registry = mock(ModelRegistry.class);
        when(registry.snapshot()).thenReturn(snapshot(1, model("m", "0.001", "0.002", "0.0001", "0.00125"),
                model("n", "0.003", "0.006", null, null)));
        RewardReporter r = reporter(client, registry, RewardComposition.ADDITIVE, log);
        r.reportAsync(outcome("wrote", "vendor:m", List.of("vendor:m", "vendor:n"), RewardComposition.ADDITIVE), 100, "m",
                new Usage(1000, 100, 1100, 200, 0, 800), "stop", OWNER);
        r.awaitIdle(Duration.ofSeconds(5));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Double>> comps = ArgumentCaptor.forClass(Map.class);
        verify(log).recordReward(eq("wrote"), anyDouble(), anyLong(), anyDouble(), comps.capture(), anyString());
        assertThat(comps.getValue()).as("ruling 2: a cache write is an investment the one-decision reward cannot see")
                .doesNotContainKey(RewardProperties.COST);
    }

    @Test
    void a3_aModelWithNoDeclaredPriceIsNotScoredAsTheCheapest() {
        PolicyClient client = mock(PolicyClient.class);
        DecisionLogger log = mock(DecisionLogger.class);
        ModelRegistry registry = mock(ModelRegistry.class);
        when(registry.snapshot()).thenReturn(snapshot(1, model("unpriced", null, null, null, null),
                model("paid", "0.001", "0.002", null, null), model("dear", "0.003", "0.006", null, null)));
        RewardReporter r = reporter(client, registry, RewardComposition.ADDITIVE, log);
        r.reportAsync(outcome("u", "vendor:unpriced", List.of("vendor:unpriced", "vendor:paid", "vendor:dear"),
                RewardComposition.ADDITIVE), 100, "unpriced", new Usage(1000, 100, 1100), "stop", OWNER);
        r.awaitIdle(Duration.ofSeconds(5));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Double>> comps = ArgumentCaptor.forClass(Map.class);
        // the cost is UNKNOWN (null), not a zero bill, and the reward has no cost component
        verify(log).recordReward(eq("u"), anyDouble(), anyLong(), isNull(), comps.capture(), anyString());
        assertThat(comps.getValue()).as("an unknown price is not a free one").doesNotContainKey(RewardProperties.COST);
    }
}
