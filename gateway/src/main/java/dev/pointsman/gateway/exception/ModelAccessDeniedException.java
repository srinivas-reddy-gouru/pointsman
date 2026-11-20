package dev.pointsman.gateway.exception;

import java.util.List;

/**
 * HTTP 403 {@code model_not_allowed} — evident intent outside the contract (REQ-S3-05): the
 * requested name (or its alias/redirect/prefix resolution) is a REAL catalog model that this
 * key's effective allowed set excludes. A permission failure, never laundered into an in-set
 * answer (inv. 5) and never retried at another provider.
 *
 * <p>The body lists the key's allowed set (what the caller CAN use) — and only that: which scope
 * LEVEL excluded the model goes to the admin channel, never the API body (D-S2-5).
 *
 * <p>Base-type mechanism (V-8, amended): 403/type/code ride this subtype through the single
 * {@code @ExceptionHandler(GatewayException.class)} — no named handler entry.
 */
public class ModelAccessDeniedException extends GatewayException {

    private final String requested;
    private final String catalogModel;
    private final List<String> allowedModels;

    /** Pre-pipeline shape (a bare allow-list denial) — kept for non-chat callers. */
    public ModelAccessDeniedException(String model) {
        this(model, model, List.of());
    }

    /** The S3 shape: carries the {@code Denied} evidence (requested name + the catalog model it
     *  evidently meant) and the allowed set for the error body. */
    public ModelAccessDeniedException(String requested, String catalogModel,
                                      List<String> allowedModels) {
        super(deniedMessage(requested, catalogModel, allowedModels),
                null, catalogModel, 403, "permission_error", ErrorCodes.MODEL_NOT_ALLOWED, null);
        this.requested = requested;
        this.catalogModel = catalogModel;
        this.allowedModels = allowedModels == null ? List.of() : List.copyOf(allowedModels);
    }

    private static String deniedMessage(String requested, String catalogModel,
                                        List<String> allowed) {
        String intent = requested != null && !requested.equals(catalogModel)
                ? "'" + requested + "' (resolves to '" + catalogModel + "')"
                : "'" + catalogModel + "'";
        String choices = allowed == null || allowed.isEmpty()
                ? "" : " Allowed models: " + allowed + ".";
        return "This API key is not permitted to use model " + intent + "." + choices;
    }

    public String requested() {
        return requested;
    }

    public String catalogModel() {
        return catalogModel;
    }

    public List<String> allowedModels() {
        return allowedModels;
    }

    /** A scope denial is the same at every provider — never retried. */
    @Override
    public boolean isRetryable() {
        return false;
    }
}
