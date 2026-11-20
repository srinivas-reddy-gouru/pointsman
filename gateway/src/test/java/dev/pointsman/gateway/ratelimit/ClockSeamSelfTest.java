package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.testkit.TestClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase-1 self-test for the Clock seam (TIME axis). Advancing a {@link TestClock} past a fixed-window
 * boundary rolls the bucket the reserve lands on — <b>deterministically, no sleep</b>. Before the seam,
 * 0 tests could express this, so B-4 was tested by manufacturing a past-bucket key. Now the boundary is a
 * clock advance. The seam is behaviour-neutral: the same path with {@code Clock.systemUTC()} is byte-identical
 * to the pre-seam {@code System.currentTimeMillis()}.
 */
class ClockSeamSelfTest extends AbstractRedisStrategyTest {

    @Test
    void advancingTheTestClockRollsTheFixedWindowBucket() {
        long windowMillis = 60_000L;
        TestClock clock = TestClock.atEpochMillis(1_000L * windowMillis);   // bucket 1000, boundary-aligned
        FixedWindowStrategy fw = new FixedWindowStrategy(executor, clock);
        CounterKey key = new CounterKey("key=clockseam-" + uniqueScope(), "gpt-4", "chat");
        Limit limit = new Limit(1_000_000, windowMillis);

        Acquisition inWindowN = fw.tryAcquire(key, 100, limit);
        clock.advance(Duration.ofMillis(windowMillis));                     // cross the tumbling boundary
        Acquisition inWindowNPlus1 = fw.tryAcquire(key, 100, limit);

        assertThat(inWindowN.keys())
                .as("a reserve after the clock crosses the boundary lands on a NEW window key")
                .isNotEqualTo(inWindowNPlus1.keys());
        assertThat(inWindowN.keys().get(0)).endsWith(":m1000");            // bucket 1000
        assertThat(inWindowNPlus1.keys().get(0)).endsWith(":m1001");       // rolled to 1001 by the clock
    }
}
