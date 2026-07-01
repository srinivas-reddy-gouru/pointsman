package io.illg.gateway.ratelimit;

/**
 * The outcome of {@link RateLimitGateway#admit}: either admitted (with a {@link RateLimitLease} to
 * reconcile + release after the provider call) or denied (which dimension + scope fired the 429). Carries
 * the tightest-scope {@code rpmRemaining} / {@code tpmRemaining} for the {@code X-RateLimit-Remaining-*}
 * headers — {@link Long#MAX_VALUE} means unlimited or not-yet-computed for that metric, and {@code 0} is
 * the metric that fired the denial.
 */
public final class Admission {

    private final boolean allowed;
    private final String dimension;
    private final String scope;
    private final RateLimitLease lease;
    private final long rpmRemaining;
    private final long tpmRemaining;

    private Admission(boolean allowed, String dimension, String scope, RateLimitLease lease,
                      long rpmRemaining, long tpmRemaining) {
        this.allowed = allowed;
        this.dimension = dimension;
        this.scope = scope;
        this.lease = lease;
        this.rpmRemaining = rpmRemaining;
        this.tpmRemaining = tpmRemaining;
    }

    static Admission admitted(RateLimitLease lease, long rpmRemaining, long tpmRemaining) {
        return new Admission(true, null, null, lease, rpmRemaining, tpmRemaining);
    }

    static Admission denied(String dimension, String scope, long rpmRemaining, long tpmRemaining) {
        return new Admission(false, dimension, scope, null, rpmRemaining, tpmRemaining);
    }

    public boolean allowed() {
        return allowed;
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

    /** The lease to reconcile + release after the provider call; only present when {@link #allowed()}. */
    public RateLimitLease lease() {
        return lease;
    }
}
