package io.illg.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.illg.gateway.tenancy.BudgetReset;
import io.illg.gateway.tenancy.VirtualKey;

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
        @JsonProperty("allowed_models") List<String> allowedModels,
        @JsonProperty("budget_usd") BigDecimal budgetUsd,
        @JsonProperty("budget_reset") BudgetReset budgetReset,
        @JsonProperty("rate_limit_rpm") Integer rateLimitRpm,
        @JsonProperty("rate_limit_tpm") Integer rateLimitTpm,
        @JsonProperty("expires_at") Instant expiresAt,
        boolean revoked,
        @JsonProperty("created_at") Instant createdAt
) {
    public static KeyResponse from(VirtualKey key) {
        return new KeyResponse(
                key.getId(),
                key.getKeyPrefix(),
                key.getLabel(),
                key.getAllowedModels(),
                key.getBudgetUsd(),
                key.getBudgetReset(),
                key.getRateLimitRpm(),
                key.getRateLimitTpm(),
                key.getExpiresAt(),
                key.isRevoked(),
                key.getCreatedAt());
    }
}
