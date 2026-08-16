package dev.pointsman.gateway.exception;

/**
 * HTTP 422 — the request needs an input capability (e.g. image input) that no available model in the
 * resolved group supports.
 *
 * <p>A correctness guard raised by the routing constraint filter: rather than send an image to a
 * text-only model and silently answer from the text alone, the request is rejected with a clear reason.
 * Non-retryable — the same request would be unservable at every text-only candidate. (Tier downgrade,
 * when configured, gets a chance to find a capable model in another tier before this is thrown.)
 */
public class ModelCapabilityException extends GatewayException {

    public ModelCapabilityException(String capability, String group) {
        super("No available model for '" + group + "' supports the required capability: " + capability,
                null, group, 422, "invalid_request_error", null);
    }

    @Override
    public boolean isRetryable() {
        return false;
    }
}
