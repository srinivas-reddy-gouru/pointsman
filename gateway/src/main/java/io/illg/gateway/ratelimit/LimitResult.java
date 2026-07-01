package io.illg.gateway.ratelimit;

/**
 * The outcome of a multi-scope {@link RateLimiter#acquire}. On denial, {@code rejectedScope} +
 * {@code rejectedStrategy} identify the first-over-wins rejector (for the {@code 429} reason / structured
 * denial log).
 */
public record LimitResult(boolean allowed, String rejectedScope, String rejectedStrategy) {

    public static LimitResult allow() {
        return new LimitResult(true, null, null);
    }

    public static LimitResult deny(String rejectedScope, String rejectedStrategy) {
        return new LimitResult(false, rejectedScope, rejectedStrategy);
    }
}
