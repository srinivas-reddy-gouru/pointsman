package io.illg.gateway.exception;

/**
 * HTTP 403 — the authenticated virtual key is not permitted to call the requested model.
 *
 * <p>Raised by the data-plane scope check (Week 4 step 4) when a key carries a non-empty
 * {@code allowedModels} list that does not include the requested model. It is a permission failure,
 * not a transient one, so the router never falls through to another provider.
 */
public class ModelAccessDeniedException extends GatewayException {

    public ModelAccessDeniedException(String model) {
        super(
            "This API key is not permitted to use model '" + model + "'",
            null, model, 403, "permission_error", ErrorCodes.MODEL_ACCESS_DENIED, null);
    }

    /** A scope denial is the same at every provider — never retried. */
    @Override
    public boolean isRetryable() {
        return false;
    }
}
