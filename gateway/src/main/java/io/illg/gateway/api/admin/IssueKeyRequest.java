package io.illg.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.illg.gateway.tenancy.AdminService;
import io.illg.gateway.tenancy.BudgetReset;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * Body for {@code POST /admin/tenants/{tenantId}/keys}. Every field is optional — an empty body
 * issues an unrestricted, non-expiring key. {@code allowed_models} empty/absent means "all models";
 * {@code budget_usd} is the cap per {@code budget_reset} window (absent reset defaults to {@code MONTHLY}).
 */
public record IssueKeyRequest(
        String label,
        @JsonProperty("allowed_models") List<String> allowedModels,
        @JsonProperty("budget_usd") BigDecimal budgetUsd,
        @JsonProperty("budget_reset") BudgetReset budgetReset,
        @JsonProperty("rate_limit_rpm") Integer rateLimitRpm,
        @JsonProperty("rate_limit_tpm") Integer rateLimitTpm,
        @JsonProperty("expires_at") Instant expiresAt
) {
    /** Used when the request has no body at all. */
    public static IssueKeyRequest empty() {
        return new IssueKeyRequest(null, null, null, null, null, null, null);
    }

    public AdminService.KeySpec toSpec() {
        return new AdminService.KeySpec(label, allowedModels, budgetUsd, budgetReset,
                rateLimitRpm, rateLimitTpm, expiresAt);
    }
}
