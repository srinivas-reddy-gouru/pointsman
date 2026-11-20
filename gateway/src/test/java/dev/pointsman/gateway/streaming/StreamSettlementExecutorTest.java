package dev.pointsman.gateway.streaming;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SHUTDOWN WAITS FOR ACCEPTED ACCOUNTING WORK. A settlement in flight when the context stops is the charge of a
 * request the gateway already served; the lifecycle stop must let it finish (bounded), never cut it off.
 */
class StreamSettlementExecutorTest {

    @Test
    void stopWaitsForASettlementInFlightAndThenCloses() throws Exception {
        StreamSettlementExecutor executor = new StreamSettlementExecutor(5_000);
        executor.start();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean completed = new AtomicBoolean();
        Thread request = Thread.ofVirtual().start(() -> executor.settle(() -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException("the settlement was interrupted", e);
            }
            completed.set(true);
        }));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(executor.inFlight()).isEqualTo(1);

        AtomicLong stopReturnedAt = new AtomicLong();
        Thread stopper = Thread.ofVirtual().start(() -> {
            executor.stop();
            stopReturnedAt.set(System.nanoTime());
        });
        Thread.sleep(300);
        assertThat(stopper.isAlive()).as("stop is waiting for the settlement").isTrue();
        assertThat(completed).isFalse();

        long releasedAt = System.nanoTime();
        release.countDown();
        stopper.join(5_000);
        request.join(5_000);
        assertThat(completed).as("the settlement finished").isTrue();
        assertThat(stopReturnedAt.get()).as("and stop returned only after it").isGreaterThan(releasedAt);
        assertThat(executor.inFlight()).isZero();
        assertThat(executor.isRunning()).isFalse();
    }

    @Test
    void stopIsBoundedAndSaysWhatItLeftBehind() throws Exception {
        StreamSettlementExecutor executor = new StreamSettlementExecutor(200);
        executor.start();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> executor.settle(() -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException ignored) {
                // released below
            }
        }));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        long before = System.currentTimeMillis();
        executor.stop();
        assertThat(System.currentTimeMillis() - before).as("bounded by the configured wait").isBetween(200L, 4_000L);
        assertThat(executor.inFlight()).as("the unfinished settlement is still counted, not forgotten").isEqualTo(1);
        release.countDown();
    }

    @Test
    void stopWaitsForAnAcceptedRequestThatHasNotBegunToSettle() throws Exception {
        // The 18 September drill: nothing in flight the instant after the server stop, yet twenty streams the stop
        // had just cut were still on their way to settle. Accepted work is counted from acceptance, not from the
        // settlement's first instruction.
        StreamSettlementExecutor executor = new StreamSettlementExecutor(5_000);
        executor.start();
        StreamSettlementExecutor.Ticket accepted = executor.accept();
        accepted.handOffToStream();
        assertThat(executor.outstanding()).isEqualTo(1);
        assertThat(executor.inFlight()).isZero();

        AtomicLong stopReturnedAt = new AtomicLong();
        Thread stopper = Thread.ofVirtual().start(() -> {
            executor.stop();
            stopReturnedAt.set(System.nanoTime());
        });
        Thread.sleep(300);
        assertThat(stopper.isAlive()).as("stop waits for the open ticket, though nothing is in flight yet").isTrue();

        AtomicBoolean settled = new AtomicBoolean();
        long settledAt = System.nanoTime();
        executor.settle(accepted, () -> settled.set(true));   // the cut stream's doFinally arrives now
        stopper.join(5_000);
        assertThat(settled).isTrue();
        assertThat(stopReturnedAt.get()).as("stop returned only after the settlement closed the ticket").isGreaterThan(settledAt);
        assertThat(executor.outstanding()).isZero();
        assertThat(executor.abandonedAtShutdown()).isZero();
    }

    @Test
    void aSynchronousRequestClosesItsTicketOnReturnAndAStreamOnlyAtSettlement() {
        StreamSettlementExecutor executor = new StreamSettlementExecutor(100);
        StreamSettlementExecutor.Ticket sync = executor.accept();
        sync.close();
        sync.close();   // idempotent: several exits may pass the same request out
        assertThat(executor.outstanding()).isZero();
        StreamSettlementExecutor.Ticket stream = executor.accept();
        stream.handOffToStream();
        assertThat(stream.handedToStream()).isTrue();
        assertThat(executor.outstanding()).isEqualTo(1);
        executor.settle(stream, () -> { });
        assertThat(executor.outstanding()).isZero();
    }

    @Test
    void anExpiredWaitReportsOpenRequestsNotJustRunningSettlements() {
        StreamSettlementExecutor executor = new StreamSettlementExecutor(200);
        executor.start();
        StreamSettlementExecutor.Ticket accepted = executor.accept();
        executor.stop();
        assertThat(executor.abandonedAtShutdown()).as("the open request is reported, not forgotten").isEqualTo(1);
        accepted.close();
    }

    // ── A REFUSED SUBMISSION IS THE ONLY FALLBACK. The first version caught RejectedExecutionException around
    //    submission AND execution, so a settlement that threw it after a side effect was rerun on the fallback
    //    thread: two ledger writes for one request. Each of these counts executions. ──

    @Test
    void aRejectedSubmissionRunsTheSettlementExactlyOnceOnTheFallback() {
        StreamSettlementExecutor executor = new StreamSettlementExecutor(100);
        executor.start();
        executor.stop();   // closed to new submissions
        java.util.concurrent.atomic.AtomicInteger executions = new java.util.concurrent.atomic.AtomicInteger();
        executor.settle(executions::incrementAndGet);
        assertThat(executions.get()).isEqualTo(1);
        assertThat(executor.lateSettlements()).isEqualTo(1);
    }

    @Test
    void aRunningSettlementThrowingRejectedExecutionRunsOnceAndPropagates() {
        StreamSettlementExecutor executor = new StreamSettlementExecutor(1_000);
        executor.start();
        java.util.concurrent.atomic.AtomicInteger executions = new java.util.concurrent.atomic.AtomicInteger();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> executor.settle(() -> {
            executions.incrementAndGet();   // the side effect, e.g. a ledger write
            throw new RejectedExecutionException("thrown by the settlement itself, not by the executor");
        })).isInstanceOf(RejectedExecutionException.class).hasMessageContaining("by the settlement itself");
        assertThat(executions.get()).as("ran once; not rerun as if the submission had been refused").isEqualTo(1);
        assertThat(executor.lateSettlements()).as("not counted as a late submission").isZero();
        assertThat(executor.inFlight()).isZero();
    }

    @Test
    void anyOtherSettlementFailureRunsOnceAndPropagates() {
        StreamSettlementExecutor executor = new StreamSettlementExecutor(1_000);
        executor.start();
        java.util.concurrent.atomic.AtomicInteger executions = new java.util.concurrent.atomic.AtomicInteger();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> executor.settle(() -> {
            executions.incrementAndGet();
            throw new IllegalArgumentException("ledger refused");
        })).isInstanceOf(IllegalArgumentException.class).hasMessage("ledger refused");
        assertThat(executions.get()).isEqualTo(1);
        assertThat(executor.lateSettlements()).isZero();
    }

    @Test
    void aFailingSettlementStillClosesItsTicketAndKeepsTheCallersInterrupt() throws Exception {
        StreamSettlementExecutor executor = new StreamSettlementExecutor(1_000);
        executor.start();
        StreamSettlementExecutor.Ticket accepted = executor.accept();
        accepted.handOffToStream();
        java.util.concurrent.atomic.AtomicInteger executions = new java.util.concurrent.atomic.AtomicInteger();
        AtomicBoolean interruptKept = new AtomicBoolean();
        AtomicReferenceHolder<Throwable> failure = new AtomicReferenceHolder<>();
        Thread caller = Thread.ofVirtual().start(() -> {
            Thread.currentThread().interrupt();   // the client's disconnect interrupts the caller
            try {
                executor.settle(accepted, () -> {
                    executions.incrementAndGet();
                    throw new RejectedExecutionException("from inside");
                });
            } catch (RuntimeException e) {
                failure.value = e;
            }
            interruptKept.set(Thread.currentThread().isInterrupted());
        });
        caller.join(5_000);
        assertThat(executions.get()).isEqualTo(1);
        assertThat(failure.value).isInstanceOf(RejectedExecutionException.class);
        assertThat(interruptKept).as("the caller's interrupt is restored after the settlement").isTrue();
        assertThat(executor.outstanding()).as("the ticket is closed whatever the settlement did").isZero();
        assertThat(executor.inFlight()).isZero();
    }

    /** A plain holder: the test wants the exception, not an assertion inside another thread. */
    static final class AtomicReferenceHolder<T> {
        volatile T value;
    }

    @Test
    void itStopsBelowBootsWebServerDrainAndStopPhases() {
        // Spring stops the HIGHEST phase first. The drain is MAX-1024 and the server stop MAX-2048; a settlement
        // executor must stop after both, so its phase must be lower than both. (The first version returned
        // Integer.MAX_VALUE and stopped before the drain.) The order against the live beans is proven by
        // StreamSettlementLifecycleOrderTest; this pins the arithmetic.
        int drain = org.springframework.boot.web.context.WebServerGracefulShutdownLifecycle.SMART_LIFECYCLE_PHASE;
        int serverStop = drain - 1024;
        assertThat(new StreamSettlementExecutor(1).getPhase()).isLessThan(serverStop).isLessThan(drain);
        assertThat(new StreamSettlementExecutor(1).getPhase()).isNotEqualTo(Integer.MAX_VALUE);
    }

    @Test
    void aSettlementArrivingAfterClosureStillRunsAndIsCountedAsLate() throws Exception {
        StreamSettlementExecutor executor = new StreamSettlementExecutor(100);
        executor.start();
        executor.stop();   // nothing in flight: closes to new submissions
        AtomicBoolean ran = new AtomicBoolean();
        Thread caller = Thread.ofVirtual().start(() -> {
            Thread.currentThread().interrupt();   // the caller's interrupt (the client's disconnect) must not reach it
            executor.settle(() -> {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    throw new IllegalStateException("the late settlement was interrupted", e);
                }
                ran.set(true);
            });
        });
        caller.join(5_000);
        assertThat(ran).as("accepted work is never refused").isTrue();
        assertThat(executor.lateSettlements()).isEqualTo(1);
        assertThat(executor.abandonedAtShutdown()).isZero();
    }

    @Test
    void aLateSettlementsFailureReachesTheCaller() {
        StreamSettlementExecutor executor = new StreamSettlementExecutor(100);
        executor.start();
        executor.stop();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> executor.settle(() -> {
            throw new IllegalArgumentException("ledger refused");
        })).isInstanceOf(IllegalArgumentException.class).hasMessage("ledger refused");
    }

    @Test
    void anExpiredShutdownWaitCountsTheAbandonedSettlement() throws Exception {
        StreamSettlementExecutor executor = new StreamSettlementExecutor(200);
        executor.start();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> executor.settle(() -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException ignored) {
                // released below
            }
        }));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        executor.stop();
        assertThat(executor.abandonedAtShutdown()).as("reported, not forgotten").isEqualTo(1);
        release.countDown();
    }
}
