package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.IdentityAdminService.LimitSpec;
import dev.pointsman.gateway.identity.KeyKind;
import dev.pointsman.gateway.tenancy.AdminException;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Body for {@code POST /admin/organizations/{orgId}/keys}. {@code allowed_models} empty/absent means
 * "all models"; {@code budget_usd} is the per-key cap, enforced over the engine's configured budget
 * window. Deliberately no {@code budget_reset} field: per-scope reset windows are not enforced by the
 * engine yet, and an accepted-but-inert knob would be worse than none (v0.2 roadmap).
 *
 * <p>V34: {@code kind} is REQUIRED with no default — 'personal' or 'service' — and it is the ONLY
 * ownership fact a creator declares. There is deliberately no owner field on this record: a
 * personal key's owner is the SESSION's account, captured by the door. A client-suppliable owner
 * would be a door to minting a key owned by whoever you would like to outlive you; an
 * {@code owner_account_id} in the body is ignored like any unknown field.
 */
public record IssueKeyRequest(
        String label,
        String kind,
        @JsonProperty("allowed_models") List<String> allowedModels,
        @JsonProperty("budget_usd") BigDecimal budgetUsd,
        @JsonProperty("rate_limit_rpm") Integer rateLimitRpm,
        @JsonProperty("rate_limit_tpm") Integer rateLimitTpm,
        @JsonProperty("expires_at") Instant expiresAt,
        @JsonProperty("default_model") String defaultModel,
        /** The key's home in the scope tree. Absent means the derived chain mirror (the org's
         *  tenant scope, or the app's group scope) - the pre-field behaviour, kept because the
         *  mirror is correct-by-construction and a refusal would break every existing caller
         *  for zero gain. Present, it must name an existing scope inside THIS org's subtree;
         *  the service refuses the platform root, and answers out-of-subtree ids exactly like
         *  unknown ones so the door confirms nothing about other tenants' trees. */
        @JsonProperty("scope_id") UUID scopeId
) {
    /** Used when the request has no body at all — which now refuses at the kind check like any other. */
    public static IssueKeyRequest empty() {
        return new IssueKeyRequest(null, null, null, null, null, null, null, null, null);
    }

    /**
     * The declared kind, refused absent or unrecognized (naming both kinds), refused for
     * 'unclassified' (nobody-was-asked cannot be declared). One parse for all three doors.
     */
    private KeyKind declaredKind() {
        if (kind == null || kind.isBlank()) {
            throw AdminException.badRequest(KeyKind.DECLARE_MESSAGE);
        }
        return switch (kind.trim().toLowerCase(Locale.ROOT)) {
            case "personal" -> KeyKind.PERSONAL;
            case "service" -> KeyKind.SERVICE;
            case "unclassified" -> throw AdminException.badRequest(
                    "unclassified records that nobody was asked - it cannot be declared; " + KeyKind.DECLARE_MESSAGE);
            default -> throw AdminException.badRequest(
                    "unknown kind '" + kind + "' - " + KeyKind.DECLARE_MESSAGE);
        };
    }

    /** The session account becomes the owner iff the declared kind is PERSONAL — never otherwise. */
    private UUID ownerFor(KeyKind declared, UUID sessionAccountId) {
        return declared == KeyKind.PERSONAL ? sessionAccountId : null;
    }

    /** The service-layer spec for an org-level key (the org comes from the request path). */
    public IdentityAdminService.KeySpec toSpec(UUID orgId, UUID sessionAccountId) {
        KeyKind declared = declaredKind();
        return new IdentityAdminService.KeySpec(label, null, null, orgId,
                new LimitSpec(rateLimitRpm, rateLimitTpm, budgetUsd, null, null),
                allowedModels, expiresAt, defaultModel, declared, ownerFor(declared, sessionAccountId),
                scopeId);
    }

    /** The spec for a workspace-scoped key: hangs off the app AND its org (the full scope chain). */
    public IdentityAdminService.KeySpec toSpec(UUID orgId, UUID appId, UUID sessionAccountId) {
        KeyKind declared = declaredKind();
        return new IdentityAdminService.KeySpec(label, null, appId, orgId,
                new LimitSpec(rateLimitRpm, rateLimitTpm, budgetUsd, null, null),
                allowedModels, expiresAt, defaultModel, declared, ownerFor(declared, sessionAccountId),
                scopeId);
    }

    /**
     * Slice 1b — the spec for a USER-ATTRIBUTED key: only {@code userId} is set; {@code issueKey}
     * resolves the app + org authoritatively from the user (D3 chain), so app/org stay null here.
     * This is what distinguishes an attributed key from 1a's standalone (user_id-null) path.
     */
    public IdentityAdminService.KeySpec toSpecForUser(UUID userId, UUID sessionAccountId) {
        KeyKind declared = declaredKind();
        return new IdentityAdminService.KeySpec(label, userId, null, null,
                new LimitSpec(rateLimitRpm, rateLimitTpm, budgetUsd, null, null),
                allowedModels, expiresAt, defaultModel, declared, ownerFor(declared, sessionAccountId),
                scopeId);
    }
}
