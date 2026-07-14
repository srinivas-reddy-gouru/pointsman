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
        @JsonProperty("effective_limits") io.illg.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits
) {
    public static KeyResponse from(ApiKey key) {
        return from(key, null);
    }

    /** List-row view — carries the server-resolved effective limits (the keys-leaf set/effective column). */
    public static KeyResponse from(ApiKey key, io.illg.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits) {
        return new KeyResponse(
                key.getId(),
                key.getKeyPrefix(),
                key.getLabel(),
                key.getStatus(),
                key.getAllowedModels(),
                key.getMaxBudget(),
                key.getRpmLimit(),
                key.getTpmLimit(),
                key.getExpiresAt(),
                key.getCreatedAt(),
                effectiveLimits);
    }
}
