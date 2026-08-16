package dev.pointsman.gateway.exception;

/**
 * HTTP 429 — provider is rate-limiting this API key or account.
 *
 * <p>Always retryable: the next provider in the fallback chain is tried immediately.
 * Resilience4j's per-provider retry handles brief transient 429s before the router
 * escalates to a different provider.
 */
public class RateLimitException extends GatewayException {

    public RateLimitException(String provider, String model, Throwable cause) {
        super(
            "Rate limit exceeded for provider '" + provider + "' model '" + model + "'",
            provider, model, 429, "rate_limit_error", ErrorCodes.RATE_LIMIT_EXCEEDED, cause);
    }

    @Override
    public boolean isRetryable() { return true; }
}
