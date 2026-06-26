package io.illg.gateway.routing.bandit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CostWindowBufferTest {

    private final CostWindowBuffer buffer = new CostWindowBuffer();

    // ── Cold start ────────────────────────────────────────────────────────────

    @Test
    void returnNeutralDuringColdStart() {
        // Fewer than WARM_THRESHOLD samples → should return neutral (0.5).
        buffer.record(0.001);
        buffer.record(0.002);
        assertThat(buffer.score(0.001)).isEqualTo(CostWindowBuffer.NEUTRAL);
    }

    @Test
    void zeroCostIsNotRecorded() {
        // Zero-cost entries (cache hits, unpriced models) must not be recorded.
        for (int i = 0; i < CostWindowBuffer.WARM_THRESHOLD; i++) {
            buffer.record(0.0);
        }
        assertThat(buffer.size()).isEqualTo(0);
    }

    // ── Warm state ────────────────────────────────────────────────────────────

    @Test
    void cheapRequestScoresHighAfterWarmUp() {
        warmUp(100, 0.01, 0.10);  // 100 costs between $0.01 and $0.10

        double cheapScore    = buffer.score(0.01);  // near p5
        double expensiveScore = buffer.score(0.10); // near p95
        assertThat(cheapScore).isGreaterThan(expensiveScore);
        assertThat(cheapScore).isGreaterThan(0.7);
        assertThat(expensiveScore).isLessThan(0.3);
    }

    @Test
    void scoreMidpointCostIsNearNeutral() {
        warmUp(100, 0.01, 0.10);
        // p5=~0.01, p95=~0.10 → midpoint=0.055 → normalised=0.5
        double midScore = buffer.score(0.055);
        assertThat(midScore).isBetween(0.35, 0.65);
    }

    @Test
    void degenerateRangeReturnsOne() {
        // All costs identical → p5 == p95 → no range → score = 1.0.
        for (int i = 0; i < 150; i++) {
            buffer.record(0.05);
        }
        assertThat(buffer.score(0.05)).isEqualTo(1.0);
    }

    // ── Ring buffer eviction ──────────────────────────────────────────────────

    @Test
    void ringBufferEvictsOldestEntries() {
        // Fill with cheap costs, then overwrite with expensive costs.
        // The cheap costs should be evicted once the buffer is full.
        for (int i = 0; i < CostWindowBuffer.CAPACITY; i++) {
            buffer.record(0.001);
        }
        // Now replace the entire buffer with expensive costs.
        for (int i = 0; i < CostWindowBuffer.CAPACITY; i++) {
            buffer.record(1.00);
        }
        // After eviction, p5 and p95 are both ~$1.00 → degenerate range → score = 1.0
        assertThat(buffer.score(1.00)).isEqualTo(1.0);
        assertThat(buffer.size()).isEqualTo(CostWindowBuffer.CAPACITY);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private void warmUp(int count, double low, double high) {
        double step = (high - low) / count;
        for (int i = 0; i < count; i++) {
            buffer.record(low + i * step);
        }
    }
}
