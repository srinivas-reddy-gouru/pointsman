package io.illg.gateway.ratelimit;

/**
 * Thrown when a rate-limit dimension denies a request. Mapped to HTTP 429 by {@code GatewayExceptionHandler}
 * with the offending {@link #dimension()} + {@link #scope()}, a bare jittered {@code Retry-After}, and the
 * {@code X-RateLimit-Remaining-*} headers. {@code rpmRemaining} / {@code tpmRemaining} are {@code 0} for the
 * metric that fired and {@link Long#MAX_VALUE} for a metric that is unlimited or was not reached.
 */
public class RateLimitDeniedException extends RuntimeException {

    private final String dimension;   // "rpm" | "concurrency" | "tpm" | "budget"
    private final String scope;       // "key" | "user" | "app" | "org" | "global" | null
    private final long rpmRemaining;
    private final long tpmRemaining;

    public RateLimitDeniedException(String dimension, String scope, long rpmRemaining, long tpmRemaining) {
        super("Rate limit exceeded: " + dimension + (scope != null ? " at scope " + scope : ""));
        this.dimension = dimension;
        this.scope = scope;
        this.rpmRemaining = rpmRemaining;
        this.tpmRemaining = tpmRemaining;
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
}
