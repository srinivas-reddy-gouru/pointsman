package io.illg.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;

import java.math.BigDecimal;

/** Body for {@code POST /admin/tenants}. {@code monthly_budget_usd} is optional (null = unlimited). */
public record CreateTenantRequest(
        @NotBlank(message = "name must not be blank")
        String name,

        @JsonProperty("monthly_budget_usd")
        BigDecimal monthlyBudgetUsd
) {
}
