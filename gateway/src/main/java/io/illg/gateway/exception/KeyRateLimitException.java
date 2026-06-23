package io.illg.gateway.exception;

/**
 * HTTP 429 — the virtual key has exceeded its requests-per-minute limit.
 *
 * <p>This is a <em>gateway-imposed</em> limit (the key's {@code rate_limit_rpm}), raised before
 * routing — distinct from {@link RateLimitException}, which represents an <em>upstream provider</em>
 * 429 and is retryable against the next provider. A key rate-limit is the caller's responsibility to
 * back off on, so it is never retried across providers.
 */
public class KeyRateLimitException extends GatewayException {

    private KeyRateLimitException(String message) {
        super(message, null, null, 429, "rate_limit_error", null);
    }

    /** The key exceeded its requests-per-minute limit. */
    public static KeyRateLimitException requestsPerMinute(int limit) {
        return new KeyRateLimitException(
            "Rate limit exceeded for this API key (" + limit + " requests/minute). Please slow down.");
    }

    /** The key exceeded its tokens-per-minute limit. */
    public static KeyRateLimitException tokensPerMinute(int limit) {
        return new KeyRateLimitException(
            "Token rate limit exceeded for this API key (" + limit + " tokens/minute). Please slow down.");
    }

    @Override
    public boolean isRetryable() {
        return false;
    }
}
