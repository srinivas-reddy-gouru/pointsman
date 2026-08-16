package dev.pointsman.gateway.ratelimit;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

/** Atomicity + release tests for {@link FixedWindowStrategy} on real Redis. */
class FixedWindowStrategyTest extends AbstractRedisStrategyTest {

    @Test
    void atomicAcquireHoldsExactLimitUnderConcurrency() throws InterruptedException {
        FixedWindowStrategy fw = new FixedWindowStrategy(executor);
        Limit limit = new Limit(50, 3_600_000);   // 1h window → no boundary crossing during the test
        CounterKey key = new CounterKey(uniqueScope(), "gpt-4", "chat");

        int admitted = countAdmitted(500, i -> fw.tryAcquire(key, 1, limit).allowed());

        assertThat(admitted).isEqualTo(50);
        long bucket = System.currentTimeMillis() / limit.windowMillis();
        long count = Long.parseLong(raw.opsForValue().get(FixedWindowStrategy.windowKey(key, bucket)));
        assertThat(count).isEqualTo(50);                                     // over-limit increments rolled back
    }

    @Test
    void releaseDecrementsTheAcquireTimeWindowCounter() {
        FixedWindowStrategy fw = new FixedWindowStrategy(executor);
        Limit limit = new Limit(50, 3_600_000);
        CounterKey key = new CounterKey(uniqueScope(), "gpt-4", "chat");
        long bucket = System.currentTimeMillis() / limit.windowMillis();

        Acquisition acq = fw.tryAcquire(key, 4, limit);                     // count = 4
        fw.release(acq);                                                    // DECR the acquire-time key by 4 → 0

        long count = Long.parseLong(raw.opsForValue().get(FixedWindowStrategy.windowKey(key, bucket)));
        assertThat(count).isEqualTo(0);
    }

    @Test
    void adjustAppliesTheDeltaToTheAcquireTimeCounter() {
        FixedWindowStrategy fw = new FixedWindowStrategy(executor);
        Limit limit = new Limit(1000, 3_600_000);
        CounterKey key = new CounterKey(uniqueScope(), "gpt-4", "chat");
        long bucket = System.currentTimeMillis() / limit.windowMillis();

        Acquisition acq = fw.tryAcquire(key, 5, limit);                     // counter = 5 (estimate)
        fw.adjust(acq, 8);                                                  // real 8 → +3 → counter 8

        long count = Long.parseLong(raw.opsForValue().get(FixedWindowStrategy.windowKey(key, bucket)));
        assertThat(count).isEqualTo(8);
    }

    @Test
    void reconcileComposesWithConcurrentAcquires() throws InterruptedException {
        FixedWindowStrategy fw = new FixedWindowStrategy(executor);
        Limit limit = new Limit(100_000, 3_600_000);   // high limit → every acquire passes
        CounterKey key = new CounterKey(uniqueScope(), "gpt-4", "chat");
        long bucket = System.currentTimeMillis() / limit.windowMillis();

        // Pre-charge an estimate of 1000, then concurrently reconcile it down to 0 while 500 acquires of +1
        // run. The 1000 absorbs the −1000 (no underflow, no clamp), so the reconcile's INCRBY must COMPOSE
        // with every concurrent acquire → final = 500. A non-composing SET-0 clamp would wipe some.
        Acquisition estimate = fw.tryAcquire(key, 1000, limit);   // counter = 1000

        int acquirers = 500;
        CountDownLatch done = new CountDownLatch(acquirers + 1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            pool.submit(() -> {
                try {
                    fw.adjust(estimate, 0);   // reconcile the 1000 estimate down to 0
                } finally {
                    done.countDown();
                }
            });
            for (int i = 0; i < acquirers; i++) {
                pool.submit(() -> {
                    try {
                        fw.tryAcquire(key, 1, limit);
                    } finally {
                        done.countDown();
                    }
                });
            }
            done.await();
        }

        long count = Long.parseLong(raw.opsForValue().get(FixedWindowStrategy.windowKey(key, bucket)));
        assertThat(count).isEqualTo(500);   // 1000 − 1000 + 500; every concurrent acquire survived the reconcile
    }

    @Test
    void adjustClampLandsOnExactlyZeroWithoutGoingNegativeThenComposes() {
        FixedWindowStrategy fw = new FixedWindowStrategy(executor);
        Limit limit = new Limit(1000, 3_600_000);
        CounterKey key = new CounterKey(uniqueScope(), "gpt-4", "chat");
        long bucket = System.currentTimeMillis() / limit.windowMillis();
        String wkey = FixedWindowStrategy.windowKey(key, bucket);

        Acquisition acq = fw.tryAcquire(key, 5, limit);   // counter = 5
        raw.opsForValue().set(wkey, "2");                 // simulate other releases having lowered it to 2
        fw.adjust(acq, 0);                                // delta = 0 − 5 = −5 → 2 − 5 = −3 → clamp

        assertThat(Long.parseLong(raw.opsForValue().get(wkey))).isEqualTo(0);   // clamped to exactly 0, not −3
        fw.tryAcquire(key, 4, limit);                     // and composes cleanly from 0
        assertThat(Long.parseLong(raw.opsForValue().get(wkey))).isEqualTo(4);
    }
}
