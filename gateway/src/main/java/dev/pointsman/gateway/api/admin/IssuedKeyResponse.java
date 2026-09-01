package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.identity.ApiKey;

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
        @JsonProperty("rate_limit_rpm") Integer rateLimitRpm,
        @JsonProperty("rate_limit_tpm") Integer rateLimitTpm,
        @JsonProperty("expires_at") Instant expiresAt,
        /** The key's home in the scope tree - declared at issuance, or the derived chain
         *  mirror when nothing was declared. Disclosed so the home is never a guess. */
        @JsonProperty("scope_id") UUID scopeId
) {
    public static IssuedKeyResponse from(ApiKey key, dev.pointsman.gateway.identity.LimitRuleReads.LimitValues own, String rawKey) {
        return new IssuedKeyResponse(
                key.getId(),
                rawKey,
                key.getKeyPrefix(),
                key.getLabel(),
                key.getAllowedModels(),
                own.budget(),
                own.rpm(),
                own.tpm(),
                key.getExpiresAt(),
                key.getScopeId());
    }
}
