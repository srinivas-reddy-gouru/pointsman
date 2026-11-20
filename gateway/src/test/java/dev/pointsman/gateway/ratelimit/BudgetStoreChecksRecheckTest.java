package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.redis.RedisBreaker;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * THE RECOVERY RECHECK. A counter store that starts answering again used to stay FENCED until the next scheduled
 * sweep, so budgeted traffic kept refusing 503 budget_recovering for up to a full check interval after the outage
 * was over - 65.6 s in the 16 September pause run at five million ledger rows, well past the 30 s recovery gate.
 *
 * <p>The breaker closing ASKS for a check; it never asserts that budgets are safe. These tests pin that
 * distinction, and the bounds that keep the ask from becoming a second way to hammer a recovering store.
 */
class BudgetStoreChecksRecheckTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AtomicLong now = new AtomicLong(1_000_000);

    /** An inspection the test drives: it records overlap and can be held open, so nothing here is a race. */
    private static final class Inspection implements java.util.function.Supplier<BudgetStoreChecks.Result> {
        final AtomicInteger started = new AtomicInteger();
        final AtomicInteger concurrent = new AtomicInteger();
        final AtomicInteger maxConcurrent = new AtomicInteger();
        final CountDownLatch entered = new CountDownLatch(1);
        volatile CountDownLatch hold;
        volatile boolean passing = true;

        @Override
        public BudgetStoreChecks.Result get() {
            started.incrementAndGet();
            // WHAT THIS INSPECTION OBSERVED, captured AT ENTRY. Reading the field at return time let a test
            // flip `passing` while an inspection was parked inside get(), so a sweep that began BEFORE the
            // store recovered still reported it recovered - which is the very confusion these tests exist to
            // tell apart, reproduced inside the fixture.
            boolean observed = passing;
            maxConcurrent.accumulateAndGet(concurrent.incrementAndGet(), Math::max);
            entered.countDown();
            try {
                CountDownLatch holding = hold;
                if (holding != null) {
                    holding.await(5, TimeUnit.SECONDS);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                concurrent.decrementAndGet();
            }
            return new BudgetStoreChecks.Result(observed, observed ? List.of() : List.of("still failing"), 1);
        }
    }

    private BudgetStoreChecks checks(Inspection inspection) {
        return new BudgetStoreChecks(null, "enforce", meters, 60_000, now::get, inspection);
    }

    @Test
    @DisplayName("one inspection at a time: the scheduled check does not join a recheck already reading the store")
    void theScheduledCheckAndARecheckNeverOverlap() throws Exception {
        Inspection inspection = new Inspection();
        inspection.hold = new CountDownLatch(1);
        BudgetStoreChecks store = checks(inspection);

        store.requestRecheck("the counter-store breaker closed");
        assertThat(inspection.entered.await(5, TimeUnit.SECONDS)).as("the recheck reached the store").isTrue();

        store.check();   // the scheduled sweep fires while the recheck holds the permit

        assertThat(inspection.started.get()).as("the scheduled check stood down").isEqualTo(1);
        inspection.hold.countDown();
        assertThat(inspection.maxConcurrent.get()).as("never two inspections at once").isEqualTo(1);
    }

    @Test
    @DisplayName("a burst of recovery events coalesces: a flapping breaker cannot become its own load")
    void recoveryEventsCoalesce() throws Exception {
        Inspection inspection = new Inspection();
        inspection.hold = new CountDownLatch(1);
        BudgetStoreChecks store = checks(inspection);

        store.requestRecheck("first");
        assertThat(inspection.entered.await(5, TimeUnit.SECONDS)).isTrue();
        for (int i = 0; i < 50; i++) {
            store.requestRecheck("flap " + i);
        }
        inspection.hold.countDown();

        long deadline = System.currentTimeMillis() + 5_000;
        while (inspection.started.get() < 2 && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertThat(inspection.started.get())
                .as("the one running inspection, plus at most one coalesced follow-up for 50 events")
                .isLessThanOrEqualTo(2);
    }

    @Test
    @DisplayName("the breaker closing lifts the fence only once the inspection itself passes")
    void theBreakerClosingAsksForAFreshCheck() throws Exception {
        Inspection inspection = new Inspection();
        BudgetStoreChecks store = checks(inspection);
        store.publish(new BudgetStoreChecks.Result(false, List.of("counter store unreachable"), now.get()));
        assertThat(store.enforcing()).as("fenced while the outage stands").isTrue();

        RedisBreaker breaker = new RedisBreaker(1, 1);
        store.observeCounterBreaker(breaker);
        assertThatThrownBy(() -> breaker.call("counters", () -> {
            throw new QueryTimeoutException("counter store down");
        })).isInstanceOf(QueryTimeoutException.class);

        Thread.sleep(5);                                   // the open window elapses
        breaker.call("counters", () -> "answered");        // the probe succeeds: the circuit CLOSES

        assertThat(inspection.entered.await(5, TimeUnit.SECONDS)).as("recovery asked for a check").isTrue();
        long deadline = System.currentTimeMillis() + 5_000;
        while (store.enforcing() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        assertThat(store.enforcing()).as("the fence lifted on the inspection's evidence").isFalse();
    }

    /**
     * THE OPPOSITE ORDERING to {@link #theScheduledCheckAndARecheckNeverOverlap}, and the one that loses the
     * trigger. A scheduled sweep takes the permit FIRST and holds it longer than the recheck was willing to
     * wait; its own result was taken before the store recovered, so it publishes a failure. The recheck had
     * already given up and cleared its flag, and with the breaker now closed no further close event is coming -
     * so budgets stayed fenced until the next scheduled sweep, which is the wait the recheck exists to remove.
     * The flag must survive until an inspection consumes it.
     */
    @Test
    @DisplayName("a scheduled sweep that outlasts the recheck's patience does not swallow the recovery")
    void aSlowScheduledSweepDoesNotLoseTheRecheck() throws Exception {
        Inspection inspection = new Inspection();
        inspection.passing = false;                 // the sweep now in flight reads the store BEFORE it recovered
        CountDownLatch sweepHolds = new CountDownLatch(1);
        inspection.hold = sweepHolds;
        BudgetStoreChecks store = checks(inspection);
        store.publish(new BudgetStoreChecks.Result(false, List.of("counter store unreachable"), now.get()));

        Thread sweep = new Thread(store::check, "scheduled-sweep");
        sweep.start();
        assertThat(inspection.entered.await(5, TimeUnit.SECONDS)).as("the sweep holds the permit").isTrue();

        store.requestRecheck("the counter-store breaker closed");
        Thread.sleep(2_500);                        // longer than the 2s the first version waited before giving up
        inspection.passing = true;                  // the store has recovered; a FRESH inspection would see it
        sweepHolds.countDown();
        sweep.join(5_000);

        long deadline = System.currentTimeMillis() + 10_000;
        while (store.enforcing() && System.currentTimeMillis() < deadline) {
            Thread.sleep(25);
        }
        assertThat(inspection.started.get())
                .as("the recheck ran after the sweep released the permit, rather than being abandoned")
                .isGreaterThanOrEqualTo(2);
        assertThat(store.enforcing())
                .as("the fence lifted on the recheck's evidence, not at the next scheduled sweep")
                .isFalse();
    }

    @Test
    @DisplayName("a recheck publishes what it found: a failing store stays fenced however it recovered")
    void aRecheckNeverAssertsAPass() throws Exception {
        Inspection inspection = new Inspection();
        inspection.passing = false;
        BudgetStoreChecks store = checks(inspection);
        store.publish(new BudgetStoreChecks.Result(false, List.of("maxmemory-policy is allkeys-lru"), now.get()));

        store.requestRecheck("the counter-store breaker closed");
        assertThat(inspection.entered.await(5, TimeUnit.SECONDS)).isTrue();

        long deadline = System.currentTimeMillis() + 2_000;
        while (System.currentTimeMillis() < deadline) {
            assertThat(store.enforcing()).as("the fence never lifts on an event alone").isTrue();
            Thread.sleep(50);
        }
    }
}
