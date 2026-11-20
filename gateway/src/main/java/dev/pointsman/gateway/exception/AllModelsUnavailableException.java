package dev.pointsman.gateway.exception;

import java.util.List;

/**
 * HTTP 503 — the fallback ladder exhausted every rung (REQ-S9-02/03): the honest limit of
 * "100% availability", stated as data. Two flavors:
 * <ul>
 *   <li>availability mode — {@code all_allowed_models_unavailable}: every E(r) member was
 *       attempted or unhealthy;</li>
 *   <li>consistency mode — {@code model_unavailable}: the named model's deployments are
 *       exhausted and the caller forbade cross-model fallback.</li>
 * </ul>
 * The handler enriches the response with {@code Retry-After} and {@code X-Attempted-Models}
 * (REQ-S10-01) via instanceof — the base-type mechanism, no named handler entry.
 */
public class AllModelsUnavailableException extends GatewayException {

    private final List<String> attemptedModels;
    private final int retryAfterSeconds;

    private AllModelsUnavailableException(String message, String code,
                                          List<String> attemptedModels, int retryAfterSeconds,
                                          Throwable cause) {
        super(message, null, null, 503, "service_unavailable", code, cause);
        this.attemptedModels = List.copyOf(attemptedModels);
        this.retryAfterSeconds = retryAfterSeconds;
    }

    /** Availability-mode exhaustion: the ladder ran out of rungs. */
    public static AllModelsUnavailableException exhausted(List<String> attemptedModels,
                                                          int retryAfterSeconds, Throwable cause) {
        return new AllModelsUnavailableException(
                "Every allowed model is currently unavailable (attempted: "
                        + String.join(", ", attemptedModels) + "). Retry shortly.",
                ErrorCodes.ALL_ALLOWED_MODELS_UNAVAILABLE, attemptedModels, retryAfterSeconds, cause);
    }

    /** Consistency-mode PRE-ATTEMPT refusal: every deployment of the pinned model was removed by
     *  a correctness filter (capability, budget) before any attempt. Distinct from
     *  {@link #consistency}: nothing was tried, so the message must not claim an attempt - and
     *  substitution or attempt would both be wrong, which is why this refuses where advisory
     *  health state does not (health-dropped pinned candidates are attempted instead; the attempt
     *  is the probe). */
    public static AllModelsUnavailableException consistencyPreAttempt(String model, int retryAfterSeconds) {
        return new AllModelsUnavailableException(
                "Model '" + model + "' has no eligible deployment for this request (removed before "
                        + "any attempt: incapable of the request or over budget) and X-Route-Mode: "
                        + "consistency forbids serving a different model instead.",
                ErrorCodes.MODEL_UNAVAILABLE, List.of(model), retryAfterSeconds, null);
    }

    /** Consistency-mode exhaustion (REQ-S9-03): same model only, all deployments failed. */
    public static AllModelsUnavailableException consistency(String model,
                                                            List<String> attemptedDeployments,
                                                            int retryAfterSeconds, Throwable cause) {
        return new AllModelsUnavailableException(
                "Model '" + model + "' is currently unavailable on every deployment (attempted: "
                        + String.join(", ", attemptedDeployments)
                        + ") and X-Route-Mode: consistency forbids cross-model fallback.",
                ErrorCodes.MODEL_UNAVAILABLE, List.of(model), retryAfterSeconds, cause);
    }

    public List<String> attemptedModels() {
        return attemptedModels;
    }

    public int retryAfterSeconds() {
        return retryAfterSeconds;
    }

    @Override
    public boolean isRetryable() {
        return false;   // the ladder already did the retrying — terminal for this request
    }
}
