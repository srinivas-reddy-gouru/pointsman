package dev.pointsman.gateway.exception;

/**
 * HTTP 404 — the requested model ID does not exist at this provider.
 *
 * <p>Common cause: a deprecated model name (e.g. {@code claude-3-haiku-20240307} was removed
 * by Anthropic). The fallback chain is attempted because the next provider may support a
 * different model under its own fallback model name.
 */
public class ModelNotFoundException extends GatewayException {

    public ModelNotFoundException(String provider, String model, Throwable cause) {
        super(
            "Model '" + model + "' not found at provider '" + provider + "'",
            provider, model, 404, "not_found_error", ErrorCodes.MODEL_NOT_FOUND, cause);
    }

    /** Retryable — a different provider may offer the substituted fallback model. */
    @Override
    public boolean isRetryable() { return true; }
}
