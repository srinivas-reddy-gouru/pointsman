package io.illg.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.illg.gateway.identity.IdentityAdminService;
import io.illg.gateway.identity.IdentityAdminService.LimitSpec;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Body for {@code POST /admin/organizations/{orgId}/keys}. Every field is optional — an empty body
 * issues an unrestricted, non-expiring key under the org. {@code allowed_models} empty/absent means
 * "all models"; {@code budget_usd} is the per-key cap, enforced over the engine's configured budget
 * window. Deliberately no {@code budget_reset} field: per-scope reset windows are not enforced by the
 * engine yet, and an accepted-but-inert knob would be worse than none (v0.2 roadmap).
 */
public record IssueKeyRequest(
        String label,
        @JsonProperty("allowed_models") List<String> allowedModels,
        @JsonProperty("budget_usd") BigDecimal budgetUsd,
        @JsonProperty("rate_limit_rpm") Integer rateLimitRpm,
        @JsonProperty("rate_limit_tpm") Integer rateLimitTpm,
        @JsonProperty("expires_at") Instant expiresAt,
        @JsonProperty("default_model") String defaultModel
) {
    /** Used when the request has no body at all. */
    public static IssueKeyRequest empty() {
        return new IssueKeyRequest(null, null, null, null, null, null, null);
    }

    /** The service-layer spec for an org-level key (the org comes from the request path). */
    public IdentityAdminService.KeySpec toSpec(UUID orgId) {
        return new IdentityAdminService.KeySpec(label, null, null, orgId,
                new LimitSpec(rateLimitRpm, rateLimitTpm, budgetUsd, null, null),
                allowedModels, Map.of(), expiresAt, defaultModel);
    }

    /** The spec for a workspace-scoped key: hangs off the app AND its org (the full scope chain). */
    public IdentityAdminService.KeySpec toSpec(UUID orgId, UUID appId) {
        return new IdentityAdminService.KeySpec(label, null, appId, orgId,
                new LimitSpec(rateLimitRpm, rateLimitTpm, budgetUsd, null, null),
                allowedModels, Map.of(), expiresAt, defaultModel);
    }

    /**
     * Slice 1b — the spec for a USER-ATTRIBUTED key: only {@code userId} is set; {@code issueKey}
     * resolves the app + org authoritatively from the user (D3 chain), so app/org stay null here.
     * This is what distinguishes an attributed key from 1a's standalone (user_id-null) path.
     */
    public IdentityAdminService.KeySpec toSpecForUser(UUID userId) {
        return new IdentityAdminService.KeySpec(label, userId, null, null,
                new LimitSpec(rateLimitRpm, rateLimitTpm, budgetUsd, null, null),
                allowedModels, Map.of(), expiresAt, defaultModel);
    }
}
