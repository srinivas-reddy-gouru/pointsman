package dev.pointsman.gateway.exception;

/**
 * HTTP 408 — the provider did not respond within the expected time.
 *
 * <p>Covers:
 * <ul>
 *   <li>HTTP 408 Request Timeout from provider</li>
 *   <li>HTTP 504 Gateway Timeout</li>
 *   <li>Java {@link java.net.SocketTimeoutException} / {@link java.util.concurrent.TimeoutException}</li>
 * </ul>
 *
 * <p>Always retryable — a different provider may respond faster.
 */
public class ProviderTimeoutException extends GatewayException {

    public ProviderTimeoutException(String provider, String model, Throwable cause) {
        super(
            "Request to provider '" + provider + "' timed out for model '" + model + "'",
            provider, model, 408, "timeout_error", ErrorCodes.PROVIDER_TIMEOUT, cause);
    }

    @Override
    public boolean isRetryable() { return true; }
}
