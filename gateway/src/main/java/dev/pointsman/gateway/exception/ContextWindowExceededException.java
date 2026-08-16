package dev.pointsman.gateway.exception;

/**
 * Thrown in two situations, both non-retryable:
 *
 * <ol>
 *   <li><b>Pre-flight (HTTP 422)</b> — raised by {@link dev.pointsman.gateway.routing.ConstraintFilter}
 *       before any provider call when every candidate in the resolved group has a declared context
 *       window smaller than the estimated prompt size. Use
 *       {@link #ContextWindowExceededException(String, int, int)}.</li>
 *   <li><b>Post-provider (HTTP 400)</b> — raised by a provider exception strategy when the provider
 *       itself rejects the prompt as too long. Use
 *       {@link #ContextWindowExceededException(String, String, Throwable)}.</li>
 * </ol>
 */
public class ContextWindowExceededException extends GatewayException {

    /** Pre-flight: all candidates in {@code groupName} have insufficient context windows. */
    public ContextWindowExceededException(String groupName, int estimated, int maxAvailable) {
        super(
            "Estimated prompt size (" + estimated + " tokens) exceeds the context window of all "
            + "candidates in group '" + groupName + "' (largest available: " + maxAvailable + " tokens). "
            + "Shorten the prompt or request a model with a larger context window.",
            "gateway", groupName, 422, "context_window_exceeded", ErrorCodes.CONTEXT_LENGTH_EXCEEDED, null);
    }

    /** Post-provider: the upstream provider rejected the prompt as too long. */
    public ContextWindowExceededException(String provider, String model, Throwable cause) {
        super(
            "Prompt exceeds the context window for model '" + model + "' at provider '" + provider + "'",
            provider, model, 400, "context_window_exceeded", ErrorCodes.CONTEXT_LENGTH_EXCEEDED, cause);
    }

    @Override
    public boolean isRetryable() { return false; }
}
