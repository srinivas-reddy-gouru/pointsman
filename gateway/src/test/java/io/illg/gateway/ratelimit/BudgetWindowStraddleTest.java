package io.illg.gateway.ratelimit;

import io.illg.gateway.testkit.TestClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B-4 (fixed-window boundary straddle) — a reconcile MUST land on the window the reserve happened in, even
 * after the clock has rolled into the next window. The fix is structural: the acquire-time bucket is baked
 * into the Redis key ({@code rl:fw:…:m<bucket>}) and preserved on the {@link Acquisition} receipt;
 * {@link FixedWindowStrategy#adjust} INCRBYs the delta on THAT stored key, never a recomputed current-time
 * bucket. So a slow request (or long stream) that reserved in window N and reconciles in N+1 charges N —
 * no phantom charge in N+1, no over-refund.
 *
 * <p><b>TIME axis, no sleeping (Phase-2b).</b> A controllable {@link TestClock} drives a GENUINE
 * acquire→advance→reconcile: {@code tryAcquire} at a fixed epoch (bucket N), {@code clock.advance(WINDOW)}
 * to roll into N+1, then {@code adjust} to the real cost. There is no manufactured past-bucket key and no
 * hand-built receipt — the reserving bucket and the receipt both come from {@code tryAcquire} itself. This
 * is the retirement of the old manufactured-key workaround now that the Clock seam exists.
 *
 * <p><b>Flip-to-red (money-code evidence standard):</b> make {@code adjust} target a recomputed current-time
 * bucket instead of {@code acquisition.keys()} and this reddens — the advanced clock puts "now" in N+1, so
 * the reserving window N keeps its stale estimate and N+1 takes a phantom charge.
 */
class BudgetWindowStraddleTest extends AbstractRedisStrategyTest {

    private static final long WINDOW_MILLIS = 60_000L;
    /** A fixed epoch aligned to a window boundary, so the bucket math reads cleanly. */
    private static final long RESERVE_EPOCH_MILLIS = 1_700_000_000_000L / WINDOW_MILLIS * WINDOW_MILLIS;

    @Test
    void reconcileLandsOnTheReservingWindowNotTheOneItStraddledInto() {
        TestClock clock = TestClock.atEpochMillis(RESERVE_EPOCH_MILLIS);
        FixedWindowStrategy fw = new FixedWindowStrategy(executor, clock);
        CounterKey key = new CounterKey("key=straddle-" + uniqueScope(), "gpt-4", "chat");
        // count high enough that a $0.50 reserve is comfortably admitted; only the window boundary matters here.
        Limit limit = new Limit(10_000_000L, WINDOW_MILLIS);

        long reservingBucket = RESERVE_EPOCH_MILLIS / WINDOW_MILLIS;
        String reservingKey = FixedWindowStrategy.windowKey(key, reservingBucket);

        // Reserve $0.50 in window N — a REAL acquire at the fixed epoch; the receipt captures bucket N's key.
        Acquisition reservedInWindowN = fw.tryAcquire(key, 500_000, limit);   // 500000 micros = $0.50
        assertThat(reservedInWindowN.allowed()).as("the reserve is admitted").isTrue();
        assertThat(reservedInWindowN.keys())
                .as("the receipt window-stamps the reserving bucket").containsExactly(reservingKey);
        assertThat(raw.opsForValue().get(reservingKey))
                .as("the reserve landed in window N").isEqualTo("500000");

        // Time rolls a full window: the strategy's clock now reads bucket N+1. The receipt still points at N.
        clock.advance(Duration.ofMillis(WINDOW_MILLIS));
        long straddledBucket = reservingBucket + 1;
        assertThat(clock.millis() / WINDOW_MILLIS)
                .as("the clock genuinely rolled into the next window").isEqualTo(straddledBucket);
        String straddledKey = FixedWindowStrategy.windowKey(key, straddledBucket);

        // Reconcile to the real $0.70 — happening AFTER the window rolled.
        fw.adjust(reservedInWindowN, 700_000);

        assertThat(raw.opsForValue().get(reservingKey))
                .as("reconcile charges the RESERVING window (B-4 window-stamp), even after the clock rolled")
                .isEqualTo("700000");
        assertThat(raw.hasKey(straddledKey))
                .as("no phantom charge in the straddled-into window N+1").isFalse();
    }
}
