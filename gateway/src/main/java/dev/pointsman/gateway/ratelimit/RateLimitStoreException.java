package dev.pointsman.gateway.ratelimit;

/**
 * Thrown when the counter store (Redis) fails <b>during an acquire</b>. The {@link LimitRuleEngine} (the
 * orchestrator; the {@code RateLimiter} it replaced is retired) rolls back
 * any scopes that did acquire before surfacing this, so nothing leaks; the caller (the dimension layer)
 * then applies its per-limit fail-open / fail-closed policy — RPM/concurrency fail open, budget fails
 * closed. Distinct from a clean denial, which is a result, not an exception.
 */
public class RateLimitStoreException extends RuntimeException {

    public RateLimitStoreException(String message, Throwable cause) {
        super(message, cause);
    }
}
