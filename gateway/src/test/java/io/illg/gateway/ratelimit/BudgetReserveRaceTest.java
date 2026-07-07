package io.illg.gateway.ratelimit;

import io.illg.gateway.testkit.ConcurrencyHarness;
import io.illg.gateway.testkit.TestClock;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B-1 (CONCURRENCY axis) — the budget reserve-race, proven as a permanent guard. A budget reservation is one
 * atomic Lua INCRBY-and-check ({@link FixedWindowStrategy}, the counter {@code BudgetDimension.reserve}
 * delegates to via {@code limiter.acquireReserving}): so N concurrent reserves against a balance that
 * affords only K can NEVER both pass — exactly K acquire, N−K are cleanly DENIED, the counter never exceeds
 * the cap, and nothing crashes. No silent overspend.
 *
 * <p><b>Deterministic contention (no sleeps):</b> the {@link ConcurrencyHarness} barrier releases all N
 * reserve attempts onto the shared Redis counter in the same instant. A {@link TestClock} pins the window
 * bucket so the counter is read back from an exact key (no boundary-straddle flake).
 *
 * <p><b>Fix-vs-guard determination:</b> already correct under contention (the atomic Lua is the gate), so
 * this is a GUARD + a mutation proving it has teeth.
 *
 * <p><b>Mutation (affordability-filter-as-gate → overspend under contention):</b> replace the atomic acquire
 * in {@link FixedWindowStrategy#tryAcquire} with a non-atomic GET-then-INCRBY (check-then-act, the classic
 * reserve-race) and this reddens — concurrent callers read the same balance, all pass the check, all reserve,
 * so more than K succeed and the counter overshoots the cap.
 */
class BudgetReserveRaceTest extends AbstractRedisStrategyTest {

    private static final long WINDOW_MILLIS = 60_000L;
    /** A fixed epoch on a window boundary → every reserve lands in one deterministic bucket. */
    private static final long EPOCH = 1_700_000_000_000L / WINDOW_MILLIS * WINDOW_MILLIS;

    @Test
    void concurrentReservesNeverOverspendTheBalance() {
        FixedWindowStrategy budget = new FixedWindowStrategy(executor, TestClock.atEpochMillis(EPOCH));
        CounterKey key = new CounterKey("key=budget-race-" + uniqueScope(), "gpt-4o", "chat");

        long price = 100_000L;              // $0.10 per reserve (micros)
        int affordable = 5;                 // the balance affords exactly 5 of them
        long cap = price * affordable;
        Limit balance = new Limit(cap, WINDOW_MILLIS);
        int callers = 20;                   // 20 concurrent requests against a balance-of-5

        ConcurrencyHarness.Results<Boolean> race =
                ConcurrencyHarness.race(callers, i -> budget.tryAcquire(key, price, balance).allowed());

        long reserved = race.results().stream().filter(Boolean::booleanValue).count();
        // (a) exactly what the balance affords reserve successfully — no over-admit under contention.
        assertThat(reserved)
                .as("exactly balance/price (%d) reserves succeed out of %d concurrent", affordable, callers)
                .isEqualTo(affordable);
        // (b) NO overspend: the budget counter never exceeds the cap (and is never negative).
        long counter = Long.parseLong(raw.opsForValue().get(
                FixedWindowStrategy.windowKey(key, EPOCH / WINDOW_MILLIS)));
        assertThat(counter)
                .as("the budget counter never exceeds the balance and never goes negative")
                .isBetween(0L, cap);
        // (c) losers are honestly DENIED, never a crash: every attempt returned a clean allow/deny.
        assertThat(race.failures()).as("no reserve attempt crashed under contention").isEmpty();
        assertThat(race.results()).hasSize(callers);
        assertThat(race.results().stream().filter(b -> !b).count())
                .as("the losers are cleanly denied (→ BudgetReserved rung / honest 402 downstream)")
                .isEqualTo(callers - affordable);
    }
}
