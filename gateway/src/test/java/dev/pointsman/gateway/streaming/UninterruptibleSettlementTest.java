package dev.pointsman.gateway.streaming;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A STREAM'S SETTLEMENT IS NOT CANCELLED BY THE CANCEL THAT TRIGGERED IT.
 *
 * <p>Two-hour mixed soaks of 16-17 September: a client that leaves a stream makes the emitter dispose the subscription,
 * and the dispose interrupts the Reactor worker - the same thread doFinally is settling on. Interruptible work in that
 * settlement then fails: the journal's FileChannel closed (soak 1, one request unsettled), and the budget counter's
 * reconcile - a Redis call - failed with "Redis command interrupted", which LimitRuleEngine.Count swallows behind a
 * once-guard, leaving the whole reservation charged (soak 2: five reservations, $0.01228 of budget ahead of the ledger).
 */
class UninterruptibleSettlementTest {

    private static final ExecutorService SETTLEMENT = Executors.newVirtualThreadPerTaskExecutor();

    @AfterAll
    static void close() {
        SETTLEMENT.shutdownNow();
    }

    @Test
    void interruptingTheCallerMidSettlementNeitherInterruptsNorAbandonsTheSettlement() throws Exception {
        CountDownLatch working = new CountDownLatch(1);
        AtomicBoolean settlementSawInterrupt = new AtomicBoolean();
        AtomicBoolean settlementCompleted = new AtomicBoolean();
        AtomicBoolean callerReturnedAfterCompletion = new AtomicBoolean();
        AtomicBoolean callerInterruptKept = new AtomicBoolean();

        Thread caller = Thread.ofVirtual().start(() -> {
            UninterruptibleSettlement.run(SETTLEMENT, () -> {
                working.countDown();
                try {
                    Thread.sleep(300);   // interruptible, like a Redis command's wait or a FileChannel write
                    settlementCompleted.set(true);
                } catch (InterruptedException e) {
                    settlementSawInterrupt.set(true);
                }
            });
            callerReturnedAfterCompletion.set(settlementCompleted.get());
            callerInterruptKept.set(Thread.currentThread().isInterrupted());
        });
        assertThat(working.await(5, TimeUnit.SECONDS)).isTrue();
        caller.interrupt();   // the dispose
        caller.join(5_000);

        assertThat(settlementSawInterrupt).as("the settlement's thread is not the one the dispose interrupts").isFalse();
        assertThat(settlementCompleted).as("the settlement ran to completion").isTrue();
        assertThat(callerReturnedAfterCompletion).as("the caller waited for it, as doFinally did before").isTrue();
        assertThat(callerInterruptKept).as("the caller's interrupt is restored for whatever it meant to stop").isTrue();
    }

    @Test
    void theSameWorkOnTheInterruptedCallerFails_theHazardThisGuardsAgainst() throws Exception {
        CountDownLatch working = new CountDownLatch(1);
        AtomicBoolean sawInterrupt = new AtomicBoolean();
        Thread caller = Thread.ofVirtual().start(() -> {
            working.countDown();
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                sawInterrupt.set(true);
            }
        });
        assertThat(working.await(5, TimeUnit.SECONDS)).isTrue();
        caller.interrupt();
        caller.join(5_000);
        assertThat(sawInterrupt).as("control: interruptible settlement work on the disposed worker is cut short").isTrue();
    }

    @Test
    void aFailureInsideTheSettlementReachesTheCaller() {
        assertThatThrownBy(() -> UninterruptibleSettlement.run(SETTLEMENT, () -> {
            throw new IllegalStateException("journal unavailable");
        })).isInstanceOf(IllegalStateException.class).hasMessage("journal unavailable");

        AtomicReference<Error> error = new AtomicReference<>();
        try {
            UninterruptibleSettlement.run(SETTLEMENT, () -> {
                throw new AssertionError("an Error is not swallowed either");
            });
        } catch (AssertionError e) {
            error.set(e);
        }
        assertThat(error.get()).hasMessage("an Error is not swallowed either");
    }

    @Test
    void anAlreadyInterruptedCallerStillSettlesAndKeepsItsInterrupt() {
        AtomicBoolean ran = new AtomicBoolean();
        Thread.currentThread().interrupt();
        try {
            UninterruptibleSettlement.run(SETTLEMENT, () -> ran.set(true));
            assertThat(ran).isTrue();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }
}
