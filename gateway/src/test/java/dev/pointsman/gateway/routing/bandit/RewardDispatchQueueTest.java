package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.routing.RoutingOutcome;
import dev.pointsman.gateway.tenancy.PricingProperties;
import dev.pointsman.gateway.registry.TestRegistries;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * WP3 1d's contract, proven: reward dispatch is BOUNDED EVERYTHING — bounded queue (overflow
 * drops-newest, counted by provenance), bounded retries (then drop, counted), bounded graceful
 * drain (shutdown cannot hang on a dead learner) — and the feedback path correlates through the
 * decision memory onto the same queue.
 */
class RewardDispatchQueueTest {

    private static final java.util.UUID OWNER = java.util.UUID.randomUUID();

    private static final int CAPACITY = 8;

    private final PolicyClient policyClient = mock(PolicyClient.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private RewardReporter reporter;

    private RewardReporter reporter(int retryAttempts, long backoffMs, long drainTimeoutMs) {
        reporter = new RewardReporter(
                policyClient,
                new RewardComputer(new RewardProperties(2000L, 1.0, null, null, null)),
                TestRegistries.ofPricing(new PricingProperties(Map.of())),
            null,   // DecisionLogger (R2) — null-guarded in unit fixtures
                new RewardProperties(2000L, 1.0, null, null, null),
                java.util.Optional.empty(),   // no JudgeScorer — the hook stays dormant
                dev.pointsman.gateway.observability.GatewayTracing.disabled(),
                meters,
                CAPACITY, retryAttempts, backoffMs, drainTimeoutMs, 15, 1_000);
        return reporter;
    }

    @AfterEach
    void shutDownConsumer() {
        if (reporter != null) {
            reporter.stop();
        }
    }

    private static RoutingOutcome outcome(String decisionId) {
        return new RoutingOutcome(decisionId, System.currentTimeMillis(), "openai:gpt-4o-mini",
                BanditStrategy.NAME, "t1:chat", BanditStrategy.PROVENANCE_POSTERIOR, null);
    }

    private double droppedCount(String reason) {
        return meters.counter("gateway.bandit.rewards.dropped",
                "reason", reason, "provenance", "posterior").count();
    }

    // ── Proof 1: the queue is bounded — flood with the learner hung ───────────

    @Test
    void floodingWithTheLearnerHungCapsAtCapacityAndCountsDrops() throws Exception {
        CountDownLatch learnerHung = new CountDownLatch(1);
        CountDownLatch firstTaken  = new CountDownLatch(1);
        doAnswer(inv -> {
            firstTaken.countDown();
            learnerHung.await(30, TimeUnit.SECONDS);   // the learner never answers until released
            return null;
        }).when(policyClient).rewardOrThrow(any());
        reporter(1, 1, 2_000);

        int flood = CAPACITY * 5 + 10;                 // 50 rewards against a capacity-8 queue
        for (int i = 0; i < flood; i++) {
            reporter.reportAsync(outcome("d-" + i), 10L, "gpt-4o-mini", new Usage(1, 1, 2), "stop", null);
        }
        assertThat(firstTaken.await(5, TimeUnit.SECONDS)).isTrue();

        // Bounded: one in delivery + at most CAPACITY queued; every other reward DROPPED, counted.
        double overflowDrops = droppedCount("overflow");
        assertThat(overflowDrops)
                .as("flood of %d against capacity %d must drop the excess, visibly", flood, CAPACITY)
                .isGreaterThanOrEqualTo(flood - CAPACITY - 1);
        assertThat(meters.get("gateway.bandit.rewards.queue.depth").gauge().value())
                .isLessThanOrEqualTo(CAPACITY);

        // Keep flooding — the bound HOLDS (no growth, only counted drops): heap-flat by structure.
        for (int i = 0; i < 100; i++) {
            reporter.reportAsync(outcome("late-" + i), 10L, "gpt-4o-mini", new Usage(1, 1, 2), "stop", null);
        }
        assertThat(meters.get("gateway.bandit.rewards.queue.depth").gauge().value())
                .isLessThanOrEqualTo(CAPACITY);
        // Deterministic total (H-③-1, was a freed-slot flake): assert the ABSOLUTE overflow count, not a
        // delta off the mid-flood snapshot. The consumer's single take() frees one queue slot at a
        // non-deterministic instant, so the second flood drops 99-or-100 (that one slot floats) — but the
        // END state is invariant: admitted = CAPACITY queued + exactly 1 in delivery (the hung learner
        // holds it), so overflow = offered - CAPACITY - 1 regardless of interleaving.
        long totalOffered = flood + 100;
        assertThat(droppedCount("overflow"))
                .as("sustained flood stays bounded: offered(%d) - capacity(%d) - 1 in delivery", totalOffered, CAPACITY)
                .isEqualTo((double) (totalOffered - CAPACITY - 1));

        learnerHung.countDown();                       // learner recovers → admitted work delivers
        reporter.awaitIdle(Duration.ofSeconds(10));
        assertThat(meters.get("gateway.bandit.rewards.delivered").counter().count())
                .isGreaterThanOrEqualTo(CAPACITY);     // everything admitted was delivered, not lost
    }

    // ── Proof 2: bounded retries, then drop-and-count ─────────────────────────

    @Test
    void aFailingRewardRetriesBoundedTimesThenDropsAndCounts() {
        doThrow(new RuntimeException("learner down")).when(policyClient).rewardOrThrow(any());
        reporter(3, 1, 2_000);

        reporter.reportAsync(outcome("d-retry"), 10L, "gpt-4o-mini", new Usage(1, 1, 2), "stop", null);
        reporter.awaitIdle(Duration.ofSeconds(5));

        verify(policyClient, times(3)).rewardOrThrow(any());   // exactly maxAttempts, no storm
        assertThat(droppedCount("retries_exhausted")).isEqualTo(1.0);
        assertThat(meters.get("gateway.bandit.rewards.delivered").counter().count()).isZero();
    }

    // ── Proof 3: graceful drain delivers; shutdown cannot hang ────────────────

    @Test
    void gracefulStopDrainsPendingRewards() {
        reporter(1, 1, 5_000);
        for (int i = 0; i < 5; i++) {
            reporter.reportAsync(outcome("d-drain-" + i), 10L, "gpt-4o-mini", new Usage(1, 1, 2), "stop", null);
        }

        reporter.stop();   // graceful: pending rewards deliver before the consumer exits

        assertThat(meters.get("gateway.bandit.rewards.delivered").counter().count()).isEqualTo(5.0);
    }

    @Test
    void shutdownWithADeadLearnerReturnsWithinTheDeadline() {
        doThrow(new RuntimeException("learner down")).when(policyClient).rewardOrThrow(any());
        reporter(3, 200, 500);   // retries eat time; the drain deadline must cut through
        for (int i = 0; i < 10; i++) {
            reporter.reportAsync(outcome("d-hang-" + i), 10L, "gpt-4o-mini", new Usage(1, 1, 2), "stop", null);
        }

        long start = System.currentTimeMillis();
        reporter.stop();
        long elapsed = System.currentTimeMillis() - start;

        assertThat(elapsed)
                .as("shutdown must be bounded by the drain deadline even with a dead learner")
                .isLessThan(3_000);
        // Undelivered remainder is visible, not vanished.
        assertThat(droppedCount("retries_exhausted") + droppedCount("shutdown"))
                .isGreaterThanOrEqualTo(1.0);
    }

    // ── Feedback correlation through the decision memory (resolves TODO(1d)) ──

    @Test
    void feedbackCorrelatesToARememberedDecisionAndSelfDescribes() {
        reporter(1, 1, 2_000);
        reporter.reportAsync(outcome("d-fb"), 10L, "gpt-4o-mini", new Usage(1, 1, 2), "stop", OWNER);
        reporter.awaitIdle(Duration.ofSeconds(5));

        boolean correlated = reporter.reportFeedback("d-fb", 1.0, OWNER);
        reporter.awaitIdle(Duration.ofSeconds(5));

        assertThat(correlated).isTrue();
        ArgumentCaptor<PolicyRewardRequest> sent = ArgumentCaptor.forClass(PolicyRewardRequest.class);
        verify(policyClient, times(2)).rewardOrThrow(sent.capture());
        PolicyRewardRequest feedback = sent.getAllValues().get(1);
        assertThat(feedback.decisionId()).isEqualTo("d-fb");
        assertThat(feedback.reward()).isEqualTo(1.0);
        assertThat(feedback.qualityScore()).isEqualTo(1.0);
        // Self-describing despite the gateway-minted id — the memory supplied key/arm/provenance.
        assertThat(feedback.tenant()).isEqualTo("t1");
        assertThat(feedback.taskType()).isEqualTo("chat");
        assertThat(feedback.arm()).isEqualTo("openai:gpt-4o-mini");
        assertThat(feedback.decisionProvenance()).isEqualTo("posterior");
    }

    @Test
    void unknownFeedbackIdIsCountedAndNeverReachesTheLearner() {
        reporter(1, 1, 2_000);

        boolean correlated = reporter.reportFeedback("never-seen", 1.0, OWNER);
        reporter.awaitIdle(Duration.ofSeconds(2));

        assertThat(correlated).isFalse();
        assertThat(meters.get("gateway.bandit.feedback.uncorrelated").counter().count()).isEqualTo(1.0);
        verify(policyClient, never()).rewardOrThrow(any());
    }
}
