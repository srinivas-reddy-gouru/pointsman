package io.illg.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.illg.gateway.tenancy.BudgetReset;
import io.illg.gateway.tenancy.VirtualKey;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Response to a successful key issuance. This is the <b>only</b> place the raw {@code key} is ever
 * returned — it is shown once and never recoverable afterwards (the gateway stores only its hash).
 * The operator must copy it now.
 */
public record IssuedKeyResponse(
        UUID id,
        String key,
        @JsonProperty("key_prefix") String keyPrefix,
        String label,
        @JsonProperty("allowed_models") List<String> allowedModels,
        @JsonProperty("budget_usd") BigDecimal budgetUsd,
        @JsonProperty("budget_reset") BudgetReset budgetReset,
        @JsonProperty("rate_limit_rpm") Integer rateLimitRpm,
        @JsonProperty("rate_limit_tpm") Integer rateLimitTpm,
        @JsonProperty("expires_at") Instant expiresAt
) {
    public static IssuedKeyResponse from(VirtualKey key, String rawKey) {
        return new IssuedKeyResponse(
                key.getId(),
                rawKey,
                key.getKeyPrefix(),
                key.getLabel(),
                key.getAllowedModels(),
                key.getBudgetUsd(),
                key.getBudgetReset(),
                key.getRateLimitRpm(),
                key.getRateLimitTpm(),
                key.getExpiresAt());
    }
}
