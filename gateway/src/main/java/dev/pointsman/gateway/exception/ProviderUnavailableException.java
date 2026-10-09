package dev.pointsman.gateway.exception;

/**
 * HTTP 503 — the provider is temporarily unavailable or overloaded.
 *
 * <p>Covers:
 * <ul>
 *   <li>HTTP 503 Service Unavailable from the provider</li>
 *   <li>Anthropic's {@code "overloaded_error"} (returned as 529 or 503)</li>
 *   <li>TCP connection refused (local Ollama not running)</li>
 * </ul>
 *
 * <p>Always retryable — the next provider in the fallback chain is tried immediately.
 */
public class ProviderUnavailableException extends GatewayException {

    public ProviderUnavailableException(String provider, String model, Throwable cause) {
        super(
            "Provider '" + provider + "' is currently unavailable" +
                (cause != null && cause.getMessage() != null ? ": " + cause.getMessage() : ""),
            provider, model, 503, "provider_unavailable", ErrorCodes.PROVIDER_UNAVAILABLE, cause);
    }

    /** The fixed text only: the constructor appends the cause's message, which is the provider's
     *  error body ({@link ProviderErrorSummary}); that stays out of every log. */
    @Override
    public String logSafeMessage() {
        return "Provider '" + getProvider() + "' is currently unavailable";
    }

    @Override
    public boolean isRetryable() { return true; }
}
