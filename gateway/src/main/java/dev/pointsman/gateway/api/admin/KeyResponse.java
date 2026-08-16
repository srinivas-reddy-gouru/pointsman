package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.identity.ApiKey;
import dev.pointsman.gateway.identity.KeyStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Key view for listings. Deliberately omits the raw secret (only the display {@code key_prefix} is
 * shown) — the raw key exists only in {@link IssuedKeyResponse} at the moment of issuance.
 */
public record KeyResponse(
        UUID id,
        @JsonProperty("key_prefix") String keyPrefix,
        String label,
        KeyStatus status,
        @JsonProperty("allowed_models") List<String> allowedModels,
        @JsonProperty("budget_usd") BigDecimal budgetUsd,
        @JsonProperty("rate_limit_rpm") Integer rateLimitRpm,
        @JsonProperty("rate_limit_tpm") Integer rateLimitTpm,
        @JsonProperty("expires_at") Instant expiresAt,
        @JsonProperty("created_at") Instant createdAt,
        // Slice 2b: server-resolved set/effective per metric (null outside the key listings). M-EFFECTIVE-FROM-SERVER.
        @JsonProperty("effective_limits") dev.pointsman.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits,
        // Slice 3c: the rollup's as-of-consistent spend triple (null = no rollup row this window).
        @JsonProperty("rollup") dev.pointsman.gateway.tenancy.BudgetRollupReader.RollupView rollup,
        // V34 surface: whose the credential is. kind always travels; owner_username is resolved
        // by the LIST endpoints in one O(page) batch (null elsewhere, and for non-personal kinds).
        dev.pointsman.gateway.identity.KeyKind kind,
        @JsonProperty("owner_account_id") UUID ownerAccountId,
        @JsonProperty("owner_username") String ownerUsername,
        // V37 semantics: COARSE - the first request of a window, per instance; null = never used.
        // Null vs old is two different stories (mistaken provisioning vs forgotten integration).
        @JsonProperty("last_used_at") java.time.Instant lastUsedAt
) {
    public static KeyResponse from(ApiKey key, dev.pointsman.gateway.identity.LimitRuleReads.LimitValues own) {
        return from(key, own, null, null, null);
    }

    /** Org-list row: effective limits resolve elsewhere; the O(page) username batch fills whose. */
    public static KeyResponse from(ApiKey key, dev.pointsman.gateway.identity.LimitRuleReads.LimitValues own, String ownerUsername) {
        return from(key, own, null, null, ownerUsername);
    }

    /** List-row view (Slice 2b) — effective limits only; no rollup (pre-3c callers). */
    public static KeyResponse from(ApiKey key, dev.pointsman.gateway.identity.LimitRuleReads.LimitValues own, dev.pointsman.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits) {
        return from(key, own, effectiveLimits, null, null);
    }

    /** List-row view (Slice 3c shape, pre-V34 callers): no username batch. */
    public static KeyResponse from(ApiKey key, dev.pointsman.gateway.identity.LimitRuleReads.LimitValues own, dev.pointsman.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits,
                                   dev.pointsman.gateway.tenancy.BudgetRollupReader.RollupView rollup) {
        return from(key, own, effectiveLimits, rollup, null);
    }

    /** The canonical row: limits + rollup + the batch-resolved owner username (V34 surface). */
    public static KeyResponse from(ApiKey key, dev.pointsman.gateway.identity.LimitRuleReads.LimitValues own, dev.pointsman.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits,
                                   dev.pointsman.gateway.tenancy.BudgetRollupReader.RollupView rollup, String ownerUsername) {
        return new KeyResponse(
                key.getId(),
                key.getKeyPrefix(),
                key.getLabel(),
                key.getStatus(),
                key.getAllowedModels(),
                own.budget(),
                own.rpm(),
                own.tpm(),
                key.getExpiresAt(),
                key.getCreatedAt(),
                effectiveLimits,
                rollup,
                key.getKind(),
                key.getOwnerAccountId(),
                ownerUsername,
                key.getLastUsedAt());
    }
}
