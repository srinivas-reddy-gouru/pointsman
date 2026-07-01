package io.illg.gateway.ratelimit;

/**
 * One scope the {@link RateLimiter} must enforce for a request: a human-readable {@code label} (for the
 * denial reason / logs), the partitioned {@link CounterKey}, the {@link RateLimitStrategy} to use at this
 * scope, and the {@link Limit}. The orchestrator holds the strategy <b>per scope</b>, so a request can
 * mix strategies across levels (e.g. token bucket at the key, sliding window at the org) and each scope's
 * rollback calls its own strategy's {@code release}.
 */
public record ScopeRule(String label, CounterKey key, RateLimitStrategy strategy, Limit limit) {
}
