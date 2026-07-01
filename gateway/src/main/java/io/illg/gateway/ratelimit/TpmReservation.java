package io.illg.gateway.ratelimit;

/**
 * A TPM reservation: the pre-call {@code acquire} of an <em>estimated</em> token count, to be corrected
 * post-call with the real count via {@link #reconcile}. Models the estimate-before / reconcile-after
 * lifecycle that RPM does not have. A "failed-open" reservation (store was down) is allowed and reconciles
 * to nothing.
 */
public final class TpmReservation {

    private final RateLimiter limiter;
    private final AcquireOutcome outcome;   // null = store was down → failed open (nothing to reconcile)

    private TpmReservation(RateLimiter limiter, AcquireOutcome outcome) {
        this.limiter = limiter;
        this.outcome = outcome;
    }

    static TpmReservation of(RateLimiter limiter, AcquireOutcome outcome) {
        return new TpmReservation(limiter, outcome);
    }

    static TpmReservation failedOpen() {
        return new TpmReservation(null, null);
    }

    public boolean allowed() {
        return outcome == null || outcome.allowed();
    }

    public String rejectedScope() {
        return outcome == null ? null : outcome.result().rejectedScope();
    }

    /** Tightest remaining tokens across the TPM scopes; {@link Long#MAX_VALUE} if unlimited / failed open. */
    public long remaining() {
        return outcome == null ? Long.MAX_VALUE : outcome.minRemaining();
    }

    /**
     * Correct the reservation to the real token count: {@code adjust} every acquired scope by
     * {@code (actualTokens − estimate)}. <b>Guarded no-op</b> when the reservation
     * {@linkplain #failedOpen() failed open} (the {@link AcquireOutcome} is null — there is no acquired
     * estimate to adjust) or was denied.
     *
     * <p><b>Accepted fail-open limitation:</b> if Redis was down at {@code reserve} (failed open) but has
     * recovered by {@code reconcile}, this request's real usage is <b>never charged</b> — the estimate was
     * never acquired, so there is nothing to adjust. That is a bounded, deliberate consequence of failing
     * open (a few uncharged requests during an outage), not a bug.
     */
    public void reconcile(long actualTokens) {
        if (outcome != null) {
            limiter.reconcile(outcome, actualTokens);
        }
    }

    /** Fully release the reservation (cross-dimension rollback when a later dimension denies). No-op if the
     *  reservation failed open or was denied. */
    public void release() {
        if (outcome != null) {
            limiter.release(outcome);
        }
    }
}
