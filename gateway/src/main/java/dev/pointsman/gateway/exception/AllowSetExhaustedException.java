package dev.pointsman.gateway.exception;

import java.util.List;
import java.util.Map;

/**
 * HTTP 403 — A\* is empty (REQ-S2-06), in one of its two flavors:
 * <ul>
 *   <li>{@code allowlist_intersection_empty} — disjoint scope levels emptied A_eff itself
 *       (admin misconfiguration; an alert names the levels on the admin channel — the API body
 *       stays coarse per D-S2-5, never leaking which level excluded what);</li>
 *   <li>{@code all_allowed_models_retired} — A_eff was non-empty but every entry is RETIRED with
 *       no applicable successor (the zombie-key state; the body lists retired→successor).</li>
 * </ul>
 * Both are permission-shaped, admin-actionable, non-retryable — 403, not 503 (D-S2-3, ruled).
 */
public class AllowSetExhaustedException extends GatewayException {

    private final Map<String, String> retiredWithSuccessors;

    private AllowSetExhaustedException(String message, String code,
                                       Map<String, String> retiredWithSuccessors) {
        super(message, null, null, 403, "permission_error", code, null);
        this.retiredWithSuccessors = Map.copyOf(retiredWithSuccessors);
    }

    /** Flavor (b): disjoint levels — the API body names no levels (D-S2-5). */
    public static AllowSetExhaustedException intersectionEmpty() {
        return new AllowSetExhaustedException(
                "This API key's effective allowed-model set is empty: the scope chain's "
                        + "allow-lists have no model in common. Contact your administrator.",
                ErrorCodes.ALLOWLIST_INTERSECTION_EMPTY, Map.of());
    }

    /** Flavor (a): everything retired — the body carries the retired→successor evidence. */
    public static AllowSetExhaustedException allRetired(Map<String, String> retiredWithSuccessors) {
        return new AllowSetExhaustedException(
                "Every model this API key allows has been retired: " + retiredEvidence(retiredWithSuccessors)
                        + ". Update the key's allow-list (or enable successor inheritance).",
                ErrorCodes.ALL_ALLOWED_MODELS_RETIRED, retiredWithSuccessors);
    }

    private static String retiredEvidence(Map<String, String> retired) {
        List<String> parts = retired.entrySet().stream()
                .map(e -> e.getValue() == null || e.getValue().isEmpty()
                        ? e.getKey() + " (no successor)"
                        : e.getKey() + " → " + e.getValue())
                .toList();
        return String.join(", ", parts);
    }

    public Map<String, String> retiredWithSuccessors() {
        return retiredWithSuccessors;
    }

    @Override
    public boolean isRetryable() {
        return false;
    }
}
