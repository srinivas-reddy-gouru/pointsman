package dev.pointsman.gateway.ratelimit;

/**
 * Thrown when a rate-limit dimension denies a request. Mapped to HTTP 429 by {@code GatewayExceptionHandler}
 * with the offending {@link #dimension()} + {@link #scope()}, a bare jittered {@code Retry-After}, and the
 * {@code X-RateLimit-Remaining-*} headers. {@code rpmRemaining} / {@code tpmRemaining} are {@code 0} for the
 * metric that fired and {@link Long#MAX_VALUE} for a metric that is unlimited or was not reached.
 */
public class RateLimitDeniedException extends RuntimeException {

    private final String dimension;   // "rpm" | "concurrency" | "tpm" | "budget"
    private final String scope;       // the LEVEL that decided: "session" | "user" | "key" | "app" | "org" | "group" | "global" | null
    private final long rpmRemaining;
    private final long tpmRemaining;
    private final Long retryAfterSeconds;   // a DERIVED wait (a throttle's), or null for the jittered default

    public RateLimitDeniedException(String dimension, String scope, long rpmRemaining, long tpmRemaining) {
        this(dimension, scope, rpmRemaining, tpmRemaining, 0);
    }

    /** A refusal that KNOWS its wait: {@code retryAfterMillis} > 0 is a throttle's derived
     *  time-to-room, surfaced as an exact {@code Retry-After} so the caller learns the real
     *  number rather than a jittered guess (or the bound). */
    public RateLimitDeniedException(String dimension, String scope, long rpmRemaining,
                                    long tpmRemaining, long retryAfterMillis) {
        super("Rate limit exceeded: " + dimension + (scope != null ? " at scope " + scope : ""));
        this.dimension = dimension;
        this.scope = scope;
        this.rpmRemaining = rpmRemaining;
        this.tpmRemaining = tpmRemaining;
        this.retryAfterSeconds = retryAfterMillis <= 0
                ? null
                : Math.max(1, (retryAfterMillis + 999) / 1000);
    }

    public String dimension() {
        return dimension;
    }

    public String scope() {
        return scope;
    }

    public long rpmRemaining() {
        return rpmRemaining;
    }

    public long tpmRemaining() {
        return tpmRemaining;
    }

    /** The derived wait in whole seconds (rounded up, min 1), or null when no wait was derived. */
    public Long retryAfterSeconds() {
        return retryAfterSeconds;
    }
}
