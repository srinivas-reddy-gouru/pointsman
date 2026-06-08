package io.illg.gateway.exception;

/**
 * HTTP 401 — provider rejected the API key or the key lacks permission.
 *
 * <p>Not retried on the <em>same</em> provider (the key won't change), but the fallback
 * chain still continues: a different provider uses a different credential.
 * If all providers return 401 the router exhausts the chain and this bubbles up as a 401.
 */
public class AuthenticationException extends GatewayException {

    public AuthenticationException(String provider, String model, Throwable cause) {
        super(
            "Authentication failed for provider '" + provider + "': " +
                (cause != null ? cause.getMessage() : "invalid or missing API key"),
            provider, model, 401, "authentication_error", cause);
    }

    /** Auth failures do not propagate to the next provider — each provider uses its own key. */
    @Override
    public boolean isRetryable() { return false; }
}
