package dev.pointsman.gateway.exception;

/**
 * HTTP 400 — the request is structurally invalid and cannot be fulfilled.
 *
 * <p>Catch-all for 400 / 422 errors that are not more specifically typed
 * (i.e., not a context-window or content-policy issue). Examples:
 * <ul>
 *   <li>Unsupported parameter for this model</li>
 *   <li>Malformed JSON in the provider request</li>
 *   <li>Invalid {@code temperature} or {@code top_p} range</li>
 * </ul>
 *
 * <p>Not retryable — the same invalid parameters will fail at every provider.
 */
public class InvalidRequestException extends GatewayException {

    public InvalidRequestException(String provider, String model, Throwable cause) {
        super(
            "Invalid request to provider '" + provider + "'" +
                (cause != null && cause.getMessage() != null ? ": " + cause.getMessage() : ""),
            provider, model, 400, "invalid_request_error", cause);
    }

    /** The fixed text only: the constructor appends the cause's message, which is the provider's
     *  error body ({@link ProviderErrorSummary}); that stays out of every log. */
    @Override
    public String logSafeMessage() {
        return "Invalid request to provider '" + getProvider() + "'";
    }

    @Override
    public boolean isRetryable() { return false; }
}
