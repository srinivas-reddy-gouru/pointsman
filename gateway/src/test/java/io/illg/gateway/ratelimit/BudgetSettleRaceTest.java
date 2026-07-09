package io.illg.gateway.ratelimit;

import io.illg.gateway.registry.RegistrySnapshot;
import io.illg.gateway.routing.Requirements;
import io.illg.gateway.testkit.ConcurrencyHarness;
import io.illg.gateway.testkit.TestClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B-6 (2c-tail, CONCURRENCY) — a request's budget reservation settles <b>exactly once</b> under a real
 * race, and the Lua clamp backstops it so the counter can never drift negative. Already-correct by
 * design (this is a GUARD, not a fix): {@link RequestBudgetGate.LiveAttempt} composes a
 * {@code synchronized}+{@code settled} once-guard (only one of reconcile/release adjusts the reservation)
 * with {@code window_adjust.lua}'s composing clamp ({@code INCRBY delta; if v<0 then INCRBY -v}).
 *
 * <p><b>Deterministic (no sleeps):</b> the {@link ConcurrencyHarness} barrier releases the two terminal
 * settle paths onto ONE reservation in the same instant; looped 50× so a single lucky interleaving proves
 * nothing.
 *
 * <p><b>Mutation (flip-to-red):</b> drop the {@code settled} guard in {@code LiveAttempt.reconcile}/
 * {@code release} → both paths adjust the reservation → {@code verify(times(1))} sees TWO → red.
 */
class BudgetSettleRaceTest extends AbstractRedisStrategyTest {

    private static final long WINDOW_MILLIS = 60_000L;
    private static final long EPOCH = 1_700_000_000_000L / WINDOW_MILLIS * WINDOW_MILLIS;

    @Test
    void concurrentReconcileAndReleaseSettleTheReservationExactlyOnce() {
        for (int iter = 0; iter < 50; iter++) {
            BudgetReservation reservation = mock(BudgetReservation.class);
            when(reservation.allowed()).thenReturn(true);
            when(reservation.validatedViaLedger()).thenReturn(false);
            BudgetDimension budget = mock(BudgetDimension.class);
            when(budget.reserve(any(), anyString(), any(), any())).thenReturn(reservation);
            AffordabilityFilter aff = mock(AffordabilityFilter.class);
            when(aff.estCost(anyString(), any(), any(), anyLong(), anyLong()))
                    .thenReturn(new BigDecimal("0.05"));
            RegistrySnapshot snap = mock(RegistrySnapshot.class);
            when(snap.isPriced(anyString())).thenReturn(true);
            when(snap.cost(anyString(), anyInt(), anyInt())).thenReturn(new BigDecimal("0.03"));

            RequestBudgetGate gate = new RequestBudgetGate(budget, aff, new SimpleMeterRegistry(),
                    null, Requirements.none(), snap, "chat", 10, 10, Optional.empty());
            BudgetGate.Attempt attempt = gate.reserve("m-settle");

            // The two terminal paths on the SAME attempt, released simultaneously by the barrier: a
            // sync serve reconciles to real usage; an aborted/failed sibling releases the estimate.
            ConcurrencyHarness.Results<Object> race = ConcurrencyHarness.race(2, i -> {
                if (i == 0) {
                    attempt.reconcile(10, 5);
                } else {
                    attempt.release();
                }
                return null;
            });

            assertThat(race.failures())
                    .as("iter %d: no settle path crashed under the race", iter).isEmpty();
            // The settled guard admits EXACTLY ONE settle — never a double-charge or double-refund.
            verify(reservation, times(1)).reconcile(any());
        }
    }

    @Test
    void aDoubleRefundCannotDriveTheBudgetCounterNegative() {
        FixedWindowStrategy budget = new FixedWindowStrategy(executor, TestClock.atEpochMillis(EPOCH));
        CounterKey key = new CounterKey("key=settle-clamp-" + uniqueScope(), "gpt-4o", "chat");
        long price = 100_000L;                                   // $0.10 (micros)
        Acquisition acq = budget.tryAcquire(key, price, new Limit(price * 10, WINDOW_MILLIS));
        assertThat(acq.allowed()).isTrue();                     // counter = price

        // Two full refunds of the estimate — the double-settle the Java guard prevents. The Lua clamp is
        // the backstop: the second refund would take the counter to -price; INCRBY -v snaps it to 0.
        budget.adjust(acq, 0L);
        budget.adjust(acq, 0L);

        String raw0 = raw.opsForValue().get(
                FixedWindowStrategy.windowKey(key, EPOCH / WINDOW_MILLIS));
        long counter = raw0 == null ? 0L : Long.parseLong(raw0);
        assertThat(counter)
                .as("the Lua clamp holds the budget counter at 0 under a double-refund — never negative")
                .isEqualTo(0L);
    }
}
