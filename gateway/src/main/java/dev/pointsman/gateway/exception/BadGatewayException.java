package dev.pointsman.gateway.exception;

/**
 * HTTP 502 — unexpected 5xx error from the upstream provider.
 *
 * <p>Covers HTTP 500 (Internal Server Error) and 502 (Bad Gateway) responses from
 * providers. These are transient server-side errors, so the fallback chain is attempted.
 *
 * <p>This is also the <em>catch-all</em> exception used when the error cannot be
 * mapped to a more specific type.
 */
public class BadGatewayException extends GatewayException {

    public BadGatewayException(String provider, String model, Throwable cause) {
        super(
            "Provider '" + provider + "' returned an unexpected error" +
                (cause != null && cause.getMessage() != null ? ": " + cause.getMessage() : ""),
            provider, model, 502, "provider_error", cause);
    }

    /** The fixed text only: the constructor appends the cause's message, which is the provider's
     *  error body ({@link ProviderErrorSummary}); that stays out of every log. */
    @Override
    public String logSafeMessage() {
        return "Provider '" + getProvider() + "' returned an unexpected error";
    }

    @Override
    public boolean isRetryable() { return true; }
}
