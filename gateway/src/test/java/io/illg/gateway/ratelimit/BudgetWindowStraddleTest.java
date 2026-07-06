package io.illg.gateway.ratelimit;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B-4 (fixed-window boundary straddle) — a reconcile MUST land on the window the reserve happened in, even
 * after the wall-clock has rolled into the next window. The fix is structural: the acquire-time bucket is
 * baked into the Redis key ({@code rl:fw:…:m<bucket>}) and preserved on the {@link Acquisition} receipt;
 * {@link FixedWindowStrategy#adjust} INCRBYs the delta on THAT stored key, never a recomputed current-time
 * bucket. So a slow request (or long stream) that reserved in window N and reconciles in N+1 charges N —
 * no phantom charge in N+1, no over-refund.
 *
 * <p>Deterministic (no sleeping): the reserving bucket is manufactured 3 windows in the past, so "now" is
 * unambiguously a later window; a correct {@code adjust} still lands on the past (reserving) key.
 *
 * <p>Flip-to-red (money-code evidence standard): make {@code adjust} target a recomputed current bucket
 * instead of the receipt's key and this reddens — the reserving window keeps the stale estimate.
 */
class BudgetWindowStraddleTest extends AbstractRedisStrategyTest {

    private static final long WINDOW_MILLIS = 60_000L;

    @Test
    void reconcileLandsOnTheReservingWindowNotTheOneItStraddledInto() {
        FixedWindowStrategy fw = new FixedWindowStrategy(executor);
        CounterKey key = new CounterKey("key=straddle-" + uniqueScope(), "gpt-4", "chat");

        long reservingBucket = System.currentTimeMillis() / WINDOW_MILLIS - 3;   // 3 windows ago (definitely rolled)
        long straddledBucket = reservingBucket + 1;                              // the window it reconciles "into"
        String reservingKey = FixedWindowStrategy.windowKey(key, reservingBucket);
        String straddledKey = FixedWindowStrategy.windowKey(key, straddledBucket);

        // Reserve $0.50 in window N: seed the reserving window's counter + a receipt that stores its key.
        raw.opsForValue().set(reservingKey, "500000");                            // 500000 micros = $0.50
        Acquisition reservedInWindowN = Acquisition.acquired(List.of(reservingKey), 500_000, 0, 0);

        // Reconcile to the real $0.70 — happening after the window rolled; the receipt still points at N.
        fw.adjust(reservedInWindowN, 700_000);

        assertThat(raw.opsForValue().get(reservingKey))
                .as("reconcile charges the RESERVING window (B-4 window-stamp)").isEqualTo("700000");
        assertThat(raw.hasKey(straddledKey))
                .as("no phantom charge in the straddled-into window").isFalse();
    }
}
