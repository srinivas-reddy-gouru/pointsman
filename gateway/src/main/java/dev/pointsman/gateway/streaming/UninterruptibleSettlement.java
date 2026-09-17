package dev.pointsman.gateway.streaming;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;

/**
 * Runs a stream's settlement where the cancellation that triggered it cannot interrupt it, and waits for it.
 *
 * <p>A client that leaves a stream makes the emitter dispose the subscription, and the dispose interrupts the Reactor
 * worker that doFinally settles on. Settlement is accounting that must complete - the budget counter's reconcile (a Redis
 * command), the concurrency release, the tallies, the journal write - and interruptible work on that thread failed: the
 * two-hour mixed soaks of 16-17 September found a journal write closed by the interrupt, and budget reconciles failing
 * with "Redis command interrupted", which the limit engine swallows behind a once-guard, leaving whole reservations
 * charged. Retrying a half-applied reconcile is not safe, so the work runs on a thread nobody else interrupts instead.
 *
 * <p>The caller keeps doFinally's semantics: it waits for completion, a failure inside the settlement reaches it, and an
 * interrupt it receives while waiting is kept and restored after the settlement has finished.
 */
public final class UninterruptibleSettlement {

    public static void run(ExecutorService settlementThreads, Runnable settlement) {
        Future<?> running = settlementThreads.submit(settlement);
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    running.get();
                    return;
                } catch (InterruptedException ignoredUntilDone) {
                    interrupted = true;   // the settlement keeps running on its own thread; keep waiting for it
                } catch (ExecutionException failed) {
                    Throwable cause = failed.getCause();
                    if (cause instanceof RuntimeException runtime) throw runtime;
                    if (cause instanceof Error error) throw error;
                    throw new IllegalStateException("stream settlement failed", cause);
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private UninterruptibleSettlement() {
    }
}
