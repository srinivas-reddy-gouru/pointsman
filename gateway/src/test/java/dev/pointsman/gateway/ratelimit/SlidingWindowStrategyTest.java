package dev.pointsman.gateway.ratelimit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Atomicity + release tests for {@link SlidingWindowStrategy} on real Redis. */
class SlidingWindowStrategyTest extends AbstractRedisStrategyTest {

    @Test
    void atomicAcquireHoldsExactLimitUnderConcurrency() throws InterruptedException {
        SlidingWindowStrategy sw = new SlidingWindowStrategy(executor);
        // 1h window → the ~1s test never crosses a window boundary; previous window is empty (estimate = cur).
        Limit limit = new Limit(50, 3_600_000);
        CounterKey key = new CounterKey(uniqueScope(), "gpt-4", "chat");

        int admitted = countAdmitted(500, i -> sw.tryAcquire(key, 1, limit).allowed());

        assertThat(admitted).isEqualTo(50);
        long win = System.currentTimeMillis() / limit.windowMillis();
        long current = Long.parseLong(raw.opsForValue().get(SlidingWindowStrategy.windowKey(key, win)));
        assertThat(current).isEqualTo(50);                                   // current-window counter exact
    }

    @Test
    void releaseDecrementsTheAcquireTimeWindowKey() {
        SlidingWindowStrategy sw = new SlidingWindowStrategy(executor);
        Limit limit = new Limit(50, 3_600_000);
        CounterKey key = new CounterKey(uniqueScope(), "gpt-4", "chat");
        long win = System.currentTimeMillis() / limit.windowMillis();

        Acquisition acq = sw.tryAcquire(key, 3, limit);                     // current = 3
        sw.release(acq);                                                    // DECR the acquire-time key by 3 → 0

        long current = Long.parseLong(raw.opsForValue().get(SlidingWindowStrategy.windowKey(key, win)));
        assertThat(current).isEqualTo(0);
    }
}
