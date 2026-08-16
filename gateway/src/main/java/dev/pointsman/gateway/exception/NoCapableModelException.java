package dev.pointsman.gateway.exception;

import java.util.List;

/**
 * HTTP 400 {@code no_capable_model_allowed} — the request demands a capability that no eligible
 * model provides (REQ-S3-08), or the caller NAMED an allowed model that cannot serve this request
 * shape (the DENIED-vs-NO_CAPABLE distinction, REQ-S3-05 note). The one place availability
 * legitimately loses: substituting a model that cannot see the image would violate visibility and
 * correctness at once (D-S3-4: never substituted). 400, not 503 — retrying will not help.
 *
 * <p>Base-type mechanism (V-8, amended): status/type/code ride this subtype through the single
 * {@code @ExceptionHandler(GatewayException.class)}; the handler adds {@code X-Missing-Capability}
 * from {@link #missingCapabilities()}.
 */
public class NoCapableModelException extends GatewayException {

    private final List<String> missingCapabilities;
    private final String namedModel;
    private final List<String> allowedModels;

    public NoCapableModelException(List<String> missingCapabilities, String namedModel,
                                   List<String> allowedModels) {
        super(buildMessage(missingCapabilities, namedModel, allowedModels),
                null, namedModel, 400, "invalid_request_error",
                ErrorCodes.NO_CAPABLE_MODEL_ALLOWED, null);
        this.missingCapabilities = List.copyOf(missingCapabilities);
        this.namedModel = namedModel;
        this.allowedModels = allowedModels == null ? List.of() : List.copyOf(allowedModels);
    }

    private static String buildMessage(List<String> missing, String namedModel,
                                       List<String> allowed) {
        String caps = String.join(", ", missing);
        if (namedModel != null) {
            return "Model '" + namedModel + "' cannot serve this request: missing " + caps + ".";
        }
        return "No model allowed for this key can serve this request (missing: " + caps
                + "). Allowed models: " + allowed + ".";
    }

    public List<String> missingCapabilities() {
        return missingCapabilities;
    }

    public String namedModel() {
        return namedModel;
    }

    public List<String> allowedModels() {
        return allowedModels;
    }

    /** A request no allowed model can shape-serve fails the same way everywhere — never retried. */
    @Override
    public boolean isRetryable() {
        return false;
    }
}
