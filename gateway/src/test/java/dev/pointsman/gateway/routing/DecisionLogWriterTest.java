package dev.pointsman.gateway.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RoutingDecision;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * R2 acceptance (4): decision logging is OFF the hot path — offer-only producers against a
 * bounded queue; a stalled writer caps at capacity with drops counted, never unbounded growth,
 * never blocking the decision path. (The same bounded-writer proof shape as the 1d reward queue.)
 */
class DecisionLogWriterTest {

    private static final int CAPACITY = 8;

    @SuppressWarnings("unchecked")
    private final DecisionLogRepository repository = mock(DecisionLogRepository.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private DecisionLogger logger;

    private DecisionLogger logger() {
        logger = new DecisionLogger(repository, new ObjectMapper(), meters,
                1.0, CAPACITY, 1_000);
        return logger;
    }

    @AfterEach
    void shutDown() {
        if (logger != null) {
            logger.stop();
        }
    }

    private static final List<RouteCandidate> CANDIDATES = List.of(
            new RouteCandidate("openai:gpt-4o-mini", "openai", "gpt-4o-mini", 3),
            new RouteCandidate("anthropic:claude-haiku-4-5", "anthropic", "claude-haiku-4-5", 1));

    @Test
    void floodingWithAStalledWriterCapsAtCapacityAndCountsDrops() throws Exception {
        CountDownLatch writerStalled = new CountDownLatch(1);
        CountDownLatch firstTaken = new CountDownLatch(1);
        doAnswer(inv -> {
            firstTaken.countDown();
            writerStalled.await(30, TimeUnit.SECONDS);
            return inv.getArgument(0);
        }).when(repository).save(any());
        logger();

        int flood = CAPACITY * 5;
        for (int i = 0; i < flood; i++) {
            logger.logStatic(RoutingDecision.of(CANDIDATES.get(0), "priority"), CANDIDATES);
        }
        assertThat(firstTaken.await(5, TimeUnit.SECONDS)).isTrue();

        assertThat(meters.get("gateway.decision_log.queue.depth").gauge().value())
                .isLessThanOrEqualTo(CAPACITY);
        assertThat(meters.get("gateway.decision_log.dropped").tag("reason", "overflow").counter().count())
                .as("excess decisions drop visibly, the queue never grows past its bound")
                .isGreaterThanOrEqualTo(flood - CAPACITY - 1);

        writerStalled.countDown();
        logger.awaitIdle(Duration.ofSeconds(10));
        assertThat(meters.get("gateway.decision_log.written").counter().count())
                .isGreaterThanOrEqualTo(CAPACITY);   // admitted rows persist once the writer recovers
    }

    @Test
    void propensityRulesForStaticStrategies() {
        // Captured via the entry the writer receives — no queue mechanics needed for the math.
        var captured = new java.util.concurrent.atomic.AtomicReference<DecisionLogEntry>();
        doAnswer(inv -> {
            captured.set(inv.getArgument(0));
            return inv.getArgument(0);
        }).when(repository).save(any());
        logger();

        // weighted-random: EXACT normalized weight of the chosen arm (3 of 4).
        logger.logStatic(RoutingDecision.of(CANDIDATES.get(0), "weighted-random"), CANDIDATES);
        logger.awaitIdle(Duration.ofSeconds(5));
        assertThat(captured.get().propensity()).isEqualTo(0.75);
        assertThat(captured.get().candidates()).contains("openai:gpt-4o-mini")
                .contains("anthropic:claude-haiku-4-5");

        // random: 1/n.
        logger.logStatic(RoutingDecision.of(CANDIDATES.get(1), "random"), CANDIDATES);
        logger.awaitIdle(Duration.ofSeconds(5));
        assertThat(captured.get().propensity()).isEqualTo(0.5);

        // deterministic-given-state strategies: 1.0, honestly.
        logger.logStatic(RoutingDecision.of(CANDIDATES.get(0), "priority"), CANDIDATES);
        logger.awaitIdle(Duration.ofSeconds(5));
        assertThat(captured.get().propensity()).isEqualTo(1.0);
    }

    @Test
    void aCostObjectiveDecisionIsLoggedUnderItsTenantWithItsTaskTypeAndNoPropensity() {
        var captured = new java.util.concurrent.atomic.AtomicReference<DecisionLogEntry>();
        doAnswer(inv -> {
            captured.set(inv.getArgument(0));
            return inv.getArgument(0);
        }).when(repository).save(any());
        logger();
        var ctx = dev.pointsman.gateway.routing.strategy.DecisionContext.of("chat", 120);
        logger.logStatic(new RoutingDecision(CANDIDATES.get(0), "d-cost", "bandit", null, "cost", ctx,
                new dev.pointsman.gateway.routing.bandit.CostObjectiveScope("group|org-1|g", List.of(dev.pointsman.gateway.routing.strategy.RouteCandidate.of("openai", "gpt-4o-mini")),
                        "org-1")), CANDIDATES);
        logger.awaitIdle(Duration.ofSeconds(5));
        assertThat(captured.get().tenant()).as("the tenant reads its own row").isEqualTo("org-1");
        assertThat(captured.get().taskType()).isEqualTo("chat");
        assertThat(captured.get().provenance()).isEqualTo("cost");
        assertThat(captured.get().propensity()).as("a posterior draw: unknown marginal").isNull();

        // a constraint that names no tenant keeps the row tenant-less, as before
        logger.logStatic(new RoutingDecision(CANDIDATES.get(0), "d-cost-2", "bandit", null, "cost", ctx,
                new dev.pointsman.gateway.routing.bandit.CostObjectiveScope("group|org-1|g", List.of(dev.pointsman.gateway.routing.strategy.RouteCandidate.of("openai", "gpt-4o-mini")))),
                CANDIDATES);
        logger.awaitIdle(Duration.ofSeconds(5));
        assertThat(captured.get().tenant()).isNull();
        assertThat(captured.get().taskType()).isNull();
    }

    @Test
    void floorRowsLogExactlyOneOverNPropensityWithTheRealSnapshot() {
        var captured = new java.util.concurrent.atomic.AtomicReference<DecisionLogEntry>();
        doAnswer(inv -> {
            captured.set(inv.getArgument(0));
            return inv.getArgument(0);
        }).when(repository).save(any());
        logger();

        var params = new dev.pointsman.gateway.routing.bandit.BanditParameters(9, java.util.Map.of(
                "t:chat", java.util.Map.of(
                        CANDIDATES.get(0).id(), new dev.pointsman.gateway.routing.bandit.ThompsonSampling.Beta(50, 5),
                        CANDIDATES.get(1).id(), new dev.pointsman.gateway.routing.bandit.ThompsonSampling.Beta(5, 50))),
                System.currentTimeMillis());
        logger.logBandit("d-floor", "t:chat", CANDIDATES, CANDIDATES.get(1),
                dev.pointsman.gateway.routing.bandit.BanditStrategy.PROVENANCE_EXPLORATION_FLOOR, params,
                DecisionLogger.unitWeights(CANDIDATES), 0.05, null);
        logger.awaitIdle(Duration.ofSeconds(5));

        // R4: a floor pick is a uniform draw — propensity EXACTLY 1/n for OPE…
        assertThat(captured.get().propensity()).isEqualTo(0.5);
        // …and the REAL posterior snapshot is logged as context (the §R4 mixture note).
        assertThat(captured.get().posteriors()).contains("50.0");
        assertThat(captured.get().paramsVersion()).isEqualTo(9L);
    }

    @Test
    void stochasticPropensitiesAreValidDistributions() {
        // R2 acceptance (2), asserted as the DISTRIBUTION property, not just per-row values:
        // over the candidate set, the rule's propensities must sum to 1 where stochastic.
        var captured = new java.util.ArrayList<Double>();
        doAnswer(inv -> {
            captured.add(((DecisionLogEntry) inv.getArgument(0)).propensity());
            return inv.getArgument(0);
        }).when(repository).save(any());
        logger();

        // weighted-random: log each candidate as the chosen arm; propensities sum to exactly 1.
        for (RouteCandidate c : CANDIDATES) {
            logger.logStatic(RoutingDecision.of(c, "weighted-random"), CANDIDATES);
        }
        logger.awaitIdle(Duration.ofSeconds(5));
        assertThat(captured.stream().mapToDouble(Double::doubleValue).sum()).isEqualTo(1.0);

        // random: 1/n per arm — sums to 1 over the candidate set.
        captured.clear();
        for (RouteCandidate c : CANDIDATES) {
            logger.logStatic(RoutingDecision.of(c, "random"), CANDIDATES);
        }
        logger.awaitIdle(Duration.ofSeconds(5));
        assertThat(captured.stream().mapToDouble(Double::doubleValue).sum()).isEqualTo(1.0);
    }
}
