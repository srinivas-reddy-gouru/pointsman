package io.illg.gateway.ratelimit;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Slice ③ Phase 3 — three NOVEL adversarial probes against the money path, distinct from the T-10 battery
 * (which tests the happy-path mechanisms). Each attacks a way a caller might mint free budget or underpay;
 * all are repelled by the window-stamped reconcile + the Lua underflow clamp. They stay as regression armor
 * around the exact vectors they probe.
 *
 * <p>A — over-refund tries to drive a counter NEGATIVE (phantom headroom); the clamp floors it at 0.
 * B — a straddled refund tries to mint free budget in the NEW window; the window-stamp lands it on the
 * reserving window instead. C — a low estimate tries to underpay; the reconcile charges the TRUE actual.
 */
class BudgetAdversarialProbeTest extends AbstractRedisStrategyTest {

    private static final long WINDOW_MILLIS = 60_000L;

    /** A — an over-refund (refunding more than the window holds) clamps at 0, never negative headroom. */
    @Test
    void overRefundCannotDriveTheCounterNegative() {
        FixedWindowStrategy fw = new FixedWindowStrategy(executor);
        CounterKey key = new CounterKey("key=adv-a-" + uniqueScope(), "gpt-4", "chat");
        long bucket = System.currentTimeMillis() / WINDOW_MILLIS;
        String k = FixedWindowStrategy.windowKey(key, bucket);

        raw.opsForValue().set(k, "300000");                                 // $0.30 actually present
        Acquisition reservedMore = Acquisition.acquired(List.of(k), 800_000, 0, 0);   // but a receipt for $0.80

        fw.adjust(reservedMore, 0);   // reconcile to $0 → delta -800000 would take the counter to -$0.50

        assertThat(Long.parseLong(raw.opsForValue().get(k)))
                .as("clamped at 0 — an over-refund never mints negative (phantom) headroom").isEqualTo(0L);
    }

    /** B — a big reserve in window N reconciled tiny AFTER the window rolled refunds N, not the new window. */
    @Test
    void aStraddledRefundCannotMintFreeBudgetInTheNewWindow() {
        FixedWindowStrategy fw = new FixedWindowStrategy(executor);
        CounterKey key = new CounterKey("key=adv-b-" + uniqueScope(), "gpt-4", "chat");
        long reservingBucket = System.currentTimeMillis() / WINDOW_MILLIS - 3;   // rolled windows ago
        String reservingKey = FixedWindowStrategy.windowKey(key, reservingBucket);
        String currentKey = FixedWindowStrategy.windowKey(key, System.currentTimeMillis() / WINDOW_MILLIS);

        raw.opsForValue().set(reservingKey, "800000");                      // reserved $0.80 in window N
        Acquisition reservedInN = Acquisition.acquired(List.of(reservingKey), 800_000, 0, 0);

        fw.adjust(reservedInN, 100_000);   // real cost only $0.10 → a $0.70 refund, "in window N+1"

        assertThat(raw.opsForValue().get(reservingKey))
                .as("the refund lands on the RESERVING window").isEqualTo("100000");
        assertThat(raw.hasKey(currentKey))
                .as("no free (negative) budget minted in the straddled-into window").isFalse();
    }

    /** C — a deliberately-low estimate cannot underpay: the reconcile charges the TRUE (higher) actual. */
    @Test
    void aLowEstimateCannotUnderpayTheReconcileChargesTheTrueActual() {
        FixedWindowStrategy fw = new FixedWindowStrategy(executor);
        CounterKey key = new CounterKey("key=adv-c-" + uniqueScope(), "gpt-4", "chat");
        long bucket = System.currentTimeMillis() / WINDOW_MILLIS;
        String k = FixedWindowStrategy.windowKey(key, bucket);

        raw.opsForValue().set(k, "50000");                                  // reserved a LOW estimate $0.05
        Acquisition lowEstimate = Acquisition.acquired(List.of(k), 50_000, 0, 0);

        fw.adjust(lowEstimate, 900_000);   // the request actually cost $0.90 (>> estimate)

        assertThat(Long.parseLong(raw.opsForValue().get(k)))
                .as("charged the TRUE actual, not the gamed-low estimate — the next request sees real spend")
                .isEqualTo(900_000L);
    }
}
