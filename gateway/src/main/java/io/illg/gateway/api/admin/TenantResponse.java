package io.illg.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.illg.gateway.tenancy.Tenant;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Tenant view returned by the admin API. */
public record TenantResponse(
        UUID id,
        String name,
        @JsonProperty("monthly_budget_usd") BigDecimal monthlyBudgetUsd,
        @JsonProperty("created_at") Instant createdAt
) {
    public static TenantResponse from(Tenant tenant) {
        return new TenantResponse(tenant.getId(), tenant.getName(),
                tenant.getMonthlyBudgetUsd(), tenant.getCreatedAt());
    }
}
