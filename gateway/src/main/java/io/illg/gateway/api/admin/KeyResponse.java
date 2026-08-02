package io.illg.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.illg.gateway.identity.ApiKey;
import io.illg.gateway.identity.KeyStatus;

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
        @JsonProperty("effective_limits") io.illg.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits,
        // Slice 3c: the rollup's as-of-consistent spend triple (null = no rollup row this window).
        @JsonProperty("rollup") io.illg.gateway.tenancy.BudgetRollupReader.RollupView rollup
) {
    public static KeyResponse from(ApiKey key, io.illg.gateway.identity.LimitRuleReads.LimitValues own) {
        return from(key, own, null, null);
    }

    /** List-row view (Slice 2b) — effective limits only; no rollup (pre-3c callers). */
    public static KeyResponse from(ApiKey key, io.illg.gateway.identity.LimitRuleReads.LimitValues own, io.illg.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits) {
        return from(key, own, effectiveLimits, null);
    }

    /** List-row view (Slice 3c) — effective limits + the rollup spend triple (the keys-leaf bar). */
    public static KeyResponse from(ApiKey key, io.illg.gateway.identity.LimitRuleReads.LimitValues own, io.illg.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits,
                                   io.illg.gateway.tenancy.BudgetRollupReader.RollupView rollup) {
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
                rollup);
    }
}
