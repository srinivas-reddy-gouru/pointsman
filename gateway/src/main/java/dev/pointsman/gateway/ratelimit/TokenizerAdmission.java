package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.exception.TokenizerBusyException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Bounded burst absorption without increasing concurrent tokenizer CPU work. */
final class TokenizerAdmission {
    private final Semaphore active;
    private final Semaphore waiting;
    private final long waitMillis;

    TokenizerAdmission(Semaphore active, int maxWaiting, long waitMillis) {
        if (maxWaiting < 0 || waitMillis < 0)
            throw new IllegalArgumentException("tokenizer max-waiting-tokenizations and admission-wait-ms must be nonnegative");
        this.active = active;
        this.waiting = new Semaphore(maxWaiting);
        this.waitMillis = waitMillis;
    }

    void acquire() {
        try {
            // Timed zero honors the active semaphore's FIFO fairness, unlike tryAcquire().
            if (active.tryAcquire(0, TimeUnit.MILLISECONDS)) return;
            if (waitMillis == 0 || !waiting.tryAcquire()) throw new TokenizerBusyException();
            try {
                if (!active.tryAcquire(waitMillis, TimeUnit.MILLISECONDS)) throw new TokenizerBusyException();
            } finally {
                waiting.release();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new TokenizerBusyException();
        }
    }
}
