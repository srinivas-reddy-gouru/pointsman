package io.illg.gateway.ratelimit;

import java.util.List;

/**
 * The result of {@link RateLimiter#acquireReserving} for the estimate-before / reconcile-after dimensions
 * (TPM, budget): the {@link LimitResult} plus the per-scope {@link Acquisition} receipts, so a later
 * {@link RateLimiter#reconcile} can {@code adjust} each acquired scope to the real cost using its
 * acquire-time keys. On a denial the acquisitions have already been rolled back — {@code reconcile}
 * no-ops on a denied outcome.
 */
public record AcquireOutcome(LimitResult result, List<ScopeRule> scopes, List<Acquisition> acquisitions) {

    public boolean allowed() {
        return result.allowed();
    }

    /**
     * The tightest remaining headroom across the acquired scopes — what a {@code X-RateLimit-Remaining-*}
     * header should show (the scope that runs out first). {@link Long#MAX_VALUE} when no scope limits this
     * metric (unlimited).
     */
    public long minRemaining() {
        long min = Long.MAX_VALUE;
        for (Acquisition a : acquisitions) {
            if (a.allowed()) {
                min = Math.min(min, a.remaining());
            }
        }
        return min;
    }
}
