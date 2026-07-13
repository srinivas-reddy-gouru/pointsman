package io.illg.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.illg.gateway.identity.AccountStatus;
import io.illg.gateway.identity.Organization;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Organization view returned by the admin API. */
public record OrganizationResponse(
        UUID id,
        String name,
        @JsonProperty("max_budget") BigDecimal maxBudget,
        // P5a: the full limit truth (additive) — a partial view invites editing blind
        @JsonProperty("rpm_limit") Integer rpmLimit,
        @JsonProperty("tpm_limit") Integer tpmLimit,
        @JsonProperty("concurrency_limit") Integer concurrencyLimit,
        @JsonProperty("budget_window") io.illg.gateway.tenancy.BudgetReset budgetWindow,
        AccountStatus status,
        @JsonProperty("created_at") Instant createdAt
) {
    public static OrganizationResponse from(Organization org) {
        return new OrganizationResponse(org.getId(), org.getName(), org.getMaxBudget(),
                org.getRpmLimit(), org.getTpmLimit(), org.getConcurrencyLimit(),
                org.getBudgetWindow(), org.getStatus(), org.getCreatedAt());
    }
}
