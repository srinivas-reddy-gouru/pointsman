package dev.pointsman.gateway.exception;

import java.time.Duration;

/**
 * HTTP 429 - the provider is rate-limiting this API key or account.
 *
 * <p>Always retryable: the fallback ladder advances past it (another key or another provider
 * may serve). It is deliberately NOT a breaker failure ({@code BreakerRecordingConfig}), for the
 * same reason billing exhaustion is not: it resolves on its own and the cooldown clock handles
 * it, per KEY since credential pools.
 *
 * <p>{@link #retryAfter()} is the wait the provider asked for, when it said: parsed from the
 * response headers by {@code RetryAfterHint} at the mapping site. Null means the provider said
 * nothing usable and the configured default cooldown applies - this exception never invents a
 * number. The cooldown ceiling is applied where the cooldown is written, not here, so the
 * exception carries the provider's ask verbatim and the log can show both.
 */
public class RateLimitException extends GatewayException {

    private final Duration retryAfter;

    public RateLimitException(String provider, String model, Throwable cause) {
        this(provider, model, cause, null);
    }

    public RateLimitException(String provider, String model, Throwable cause, Duration retryAfter) {
        super(
            "Rate limit exceeded for provider '" + provider + "' model '" + model + "'"
                    + (retryAfter != null ? " (provider asked for " + retryAfter.toSeconds() + "s)" : ""),
            provider, model, 429, "rate_limit_error", ErrorCodes.RATE_LIMIT_EXCEEDED, cause);
        this.retryAfter = retryAfter;
    }

    /** The provider's own wait hint, or null when it gave none. Never clamped here. */
    public Duration retryAfter() {
        return retryAfter;
    }

    @Override
    public boolean isRetryable() { return true; }
}
