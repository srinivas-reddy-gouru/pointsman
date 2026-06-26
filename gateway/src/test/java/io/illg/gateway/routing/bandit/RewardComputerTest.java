package io.illg.gateway.routing.bandit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class RewardComputerTest {

    private final CostWindowBuffer buffer   = new CostWindowBuffer();
    // SLO = 2000 ms for all tests
    private final RewardComputer   computer = new RewardComputer(2000L, buffer);

    // ── Perfect response ──────────────────────────────────────────────────────

    @Test
    void perfectResponseScoresMaximum() {
        // 0ms, stop reason, cold-start cost neutral (0.5)
        double reward = computer.compute(0, 0.01, "stop");
        // latency=1.0, cost=0.5 (cold), stop=1.0
        double expected = 0.40 * 1.0 + 0.35 * 0.5 + 0.25 * 1.0;
        assertThat(reward).isCloseTo(expected, within(0.001));
    }

    // ── Latency signal ────────────────────────────────────────────────────────

    @Test
    void latencyAtSloScoresZeroLatencyComponent() {
        // actual = SLO → latency_score = 0
        double reward = computer.compute(2000, 0.01, "stop");
        // latency=0.0, cost=0.5, stop=1.0
        double expected = 0.40 * 0.0 + 0.35 * 0.5 + 0.25 * 1.0;
        assertThat(reward).isCloseTo(expected, within(0.001));
    }

    @Test
    void latencyBeyondSloDoesNotGoNegative() {
        double reward = computer.compute(5000, 0.01, "stop");
        assertThat(reward).isGreaterThanOrEqualTo(0.0);
    }

    @Test
    void halfSloLatencyScoresHalfPoint() {
        double reward = computer.compute(1000, 0.01, "stop");
        // latency_score = max(0, 1 - 1000/2000) = 0.5
        double latencyComponent = 0.40 * 0.5;
        assertThat(reward).isGreaterThan(latencyComponent);
    }

    // ── Stop reason signal ────────────────────────────────────────────────────

    @Test
    void truncatedResponseScoresZeroStopComponent() {
        double stop   = computer.compute(500, 0.01, "stop");
        double length = computer.compute(500, 0.01, "length");
        assertThat(stop).isGreaterThan(length);
        // The difference should be exactly 0.25 (the stop weight)
        assertThat(stop - length).isCloseTo(0.25, within(0.001));
    }

    @Test
    void unknownFinishReasonCountsAsTruncated() {
        double unknown = computer.compute(500, 0.01, "content_filter");
        double length  = computer.compute(500, 0.01, "length");
        assertThat(unknown).isCloseTo(length, within(0.001));
    }

    @Test
    void nullFinishReasonCountsAsTruncated() {
        double nullReason = computer.compute(500, 0.01, null);
        double length     = computer.compute(500, 0.01, "length");
        assertThat(nullReason).isCloseTo(length, within(0.001));
    }

    // ── Reward bounds ─────────────────────────────────────────────────────────

    @Test
    void rewardIsAlwaysInZeroToOneRange() {
        assertThat(computer.compute(0, 0.001, "stop")).isBetween(0.0, 1.0);
        assertThat(computer.compute(9999, 100.0, "length")).isBetween(0.0, 1.0);
    }

    // ── Cost signal (warm buffer) ─────────────────────────────────────────────

    @Test
    void warmBufferMakesCostSignalDifferentiate() {
        // Fill buffer with costs between $0.01 and $0.10
        for (int i = 0; i < 100; i++) {
            buffer.record(0.01 + i * 0.001);
        }
        double cheapReward     = computer.compute(1000, 0.01, "stop");
        double expensiveReward = computer.compute(1000, 0.10, "stop");
        assertThat(cheapReward).isGreaterThan(expensiveReward);
    }
}
