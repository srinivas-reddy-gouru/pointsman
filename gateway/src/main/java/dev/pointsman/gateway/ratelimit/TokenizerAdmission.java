package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.exception.TokenizerBusyException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Bounded burst absorption without increasing concurrent tokenizer CPU work. Its state is observable (v1 qualification
 *  gate 3, Q03.02): tokenizations running, requests waiting for a slot, and refusals. */
final class TokenizerAdmission {
    private final Semaphore active;
    private final Semaphore waiting;
    private final long waitMillis;
    private final int activeCapacity;
    private final int waitingCapacity;
    private final java.util.concurrent.atomic.AtomicLong refused = new java.util.concurrent.atomic.AtomicLong();

    TokenizerAdmission(Semaphore active, int maxWaiting, long waitMillis) {
        if (maxWaiting < 0 || waitMillis < 0)
            throw new IllegalArgumentException("tokenizer max-waiting-tokenizations and admission-wait-ms must be nonnegative");
        this.active = active;
        this.waiting = new Semaphore(maxWaiting);
        this.waitMillis = waitMillis;
        this.activeCapacity = active.availablePermits();
        this.waitingCapacity = maxWaiting;
    }

    /** Tokenizations holding a slot now. */
    int active() {
        return Math.max(0, activeCapacity - active.availablePermits());
    }

    /** Requests waiting for a slot now (never above the configured maximum). */
    int waiting() {
        return Math.max(0, waitingCapacity - waiting.availablePermits());
    }

    /** Requests refused (no slot and no room to wait, or the wait elapsed). */
    long refused() {
        return refused.get();
    }

    int activeCapacity() { return activeCapacity; }
    int waitingCapacity() { return waitingCapacity; }
    long waitMillis() { return waitMillis; }

    void acquire() {
        try {
            // Timed zero honors the active semaphore's FIFO fairness, unlike tryAcquire().
            if (active.tryAcquire(0, TimeUnit.MILLISECONDS)) return;
            if (waitMillis == 0 || !waiting.tryAcquire()) throw busy();
            try {
                if (!active.tryAcquire(waitMillis, TimeUnit.MILLISECONDS)) throw busy();
            } finally {
                waiting.release();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw busy();
        }
    }

    private TokenizerBusyException busy() {
        refused.incrementAndGet();
        return new TokenizerBusyException();
    }
}
