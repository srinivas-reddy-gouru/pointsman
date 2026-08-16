package dev.pointsman.gateway.ratelimit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * An in-flight concurrency slot, <b>held for the whole request duration</b> (unlike the per-request charge
 * of RPM/TPM/budget). {@link #release()} frees every held gauge entry and is <b>idempotent</b> — safe to
 * call from both a servlet {@code finally} and a stream {@code doFinally}, so it fires on client
 * disconnect and error, not just clean success. A slot that is never released is the failure the gauge's
 * max-duration score-eviction backstops, but this is the primary, disconnect-safe release path.
 *
 * <p>Implements {@link AutoCloseable} so a non-streaming call can {@code try (var slot = …)}.
 */
public final class ConcurrencySlot implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ConcurrencySlot.class);

    private final ConcurrencyGauge gauge;
    private final List<ConcurrencyDimension.ConcScope> held;   // null when denied / failed-open
    private final String requestId;
    private final boolean allowed;
    private final String rejectedScope;
    private final AtomicBoolean released = new AtomicBoolean(false);

    private ConcurrencySlot(ConcurrencyGauge gauge, List<ConcurrencyDimension.ConcScope> held,
                            String requestId, boolean allowed, String rejectedScope) {
        this.gauge = gauge;
        this.held = held;
        this.requestId = requestId;
        this.allowed = allowed;
        this.rejectedScope = rejectedScope;
    }

    static ConcurrencySlot held(ConcurrencyGauge gauge, List<ConcurrencyDimension.ConcScope> held, String requestId) {
        return new ConcurrencySlot(gauge, held, requestId, true, null);
    }

    static ConcurrencySlot denied(String rejectedScope) {
        return new ConcurrencySlot(null, null, null, false, rejectedScope);
    }

    static ConcurrencySlot failedOpen() {
        return new ConcurrencySlot(null, null, null, true, null);
    }

    public boolean allowed() {
        return allowed;
    }

    public String rejectedScope() {
        return rejectedScope;
    }

    /**
     * Release every held gauge slot. Idempotent (a second call is a no-op), so it is safe to wire into both
     * a {@code finally} and a stream {@code doFinally}. Best-effort per scope: a failed {@code ZREM} is
     * logged and skipped (the gauge's score-eviction reclaims it), never thrown.
     */
    public void release() {
        if (held == null || !released.compareAndSet(false, true)) {
            return;
        }
        for (ConcurrencyDimension.ConcScope scope : held) {
            try {
                gauge.release(scope.scopeId(), requestId);
            } catch (RuntimeException e) {
                log.warn("Concurrency release failed for scope {} (reclaimed later by score-eviction): {}",
                        scope.label(), e.toString());
            }
        }
    }

    @Override
    public void close() {
        release();
    }
}
