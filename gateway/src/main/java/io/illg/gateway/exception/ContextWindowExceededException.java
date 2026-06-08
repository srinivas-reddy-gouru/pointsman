package io.illg.gateway.exception;

/**
 * HTTP 400 — the prompt is too long for this model's context window.
 *
 * <p>Not retryable: the same prompt will exceed the context window at every provider
 * (context windows are similar across frontier models). The caller must shorten the
 * input or switch to a model with a larger context window explicitly.
 */
public class ContextWindowExceededException extends GatewayException {

    public ContextWindowExceededException(String provider, String model, Throwable cause) {
        super(
            "Prompt exceeds the context window for model '" + model + "' at provider '" + provider + "'",
            provider, model, 400, "context_window_exceeded", cause);
    }

    @Override
    public boolean isRetryable() { return false; }
}
