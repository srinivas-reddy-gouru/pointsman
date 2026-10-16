package dev.pointsman.gateway.exception;

/**
 * HTTP 400 — strict resolution modes only ({@code unknown-model: reject | resolve-only},
 * REQ-S3-06): the name resolved to nothing and blank-collapse is off, so the request is
 * unservable by policy ({@code model_unresolvable}). Under the default
 * {@code fallback-to-allowed} mode this exception is unreachable from resolution — blank and
 * unresolvable requests never fail while E(r) is non-empty (inv. 6).
 *
 * <p>The no-arg shape (bare "model required") survives for legacy callers outside the pipeline.
 */
public class MissingModelException extends GatewayException {

    public MissingModelException() {
        super("you must provide a model parameter.", null, null, 400, "invalid_request_error", null);
    }

    /** Fail fast on an omitted model: 400 {@code model_required} ({@code omitted-model: refuse}). */
    public static MissingModelException required() {
        return new MissingModelException(true);
    }

    private MissingModelException(boolean omitted) {
        super("This request names no model, and this gateway is configured to require one "
                        + "(pointsman.resolution.omitted-model: refuse). Set the model field.",
                null, null, 400, "invalid_request_error", ErrorCodes.MODEL_REQUIRED, null);
    }

    /** Strict-mode unresolvable: the 400 {@code model_unresolvable} of REQ-S3-06. */
    public MissingModelException(String requested) {
        super("Model '" + requested + "' could not be resolved, and this key's resolution policy "
                        + "does not permit fallback (unknown-model: reject/resolve-only).",
                null, requested, 400, "invalid_request_error",
                ErrorCodes.MODEL_UNRESOLVABLE, null);
    }

    @Override
    public boolean isRetryable() {
        return false;
    }
}
