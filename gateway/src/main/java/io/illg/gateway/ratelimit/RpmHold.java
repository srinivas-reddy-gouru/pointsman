package io.illg.gateway.ratelimit;

/**
 * A releasable RPM acquire. Like the reservations but with <b>no reconcile</b> — a request counts as one
 * request regardless of how it turns out. The gateway holds it so that a <em>later</em> dimension's denial
 * can roll the RPM increment back (nothing left half-held).
 */
public final class RpmHold {

    private final RateLimiter limiter;
    private final AcquireOutcome outcome;   // null = store was down → failed open (nothing to roll back)

    private RpmHold(RateLimiter limiter, AcquireOutcome outcome) {
        this.limiter = limiter;
        this.outcome = outcome;
    }

    static RpmHold of(RateLimiter limiter, AcquireOutcome outcome) {
        return new RpmHold(limiter, outcome);
    }

    static RpmHold failedOpen() {
        return new RpmHold(null, null);
    }

    public boolean allowed() {
        return outcome == null || outcome.allowed();
    }

    public String rejectedScope() {
        return outcome == null ? null : outcome.result().rejectedScope();
    }

    /** Tightest remaining requests across the RPM scopes; {@link Long#MAX_VALUE} if unlimited / failed open. */
    public long remaining() {
        return outcome == null ? Long.MAX_VALUE : outcome.minRemaining();
    }

    /** Roll back the RPM increment (cross-dimension rollback when a later dimension denies). */
    public void release() {
        if (outcome != null) {
            limiter.release(outcome);
        }
    }
}
