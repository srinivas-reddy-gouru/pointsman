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
        @JsonProperty("created_at") Instant createdAt,
        // Batched per-page child counts (null outside the roster listing). Display-only, never a
        // sort key. Slice 1b makes users_count live (was a dimmed placeholder in 1a).
        @JsonProperty("apps_count") Long appsCount,
        @JsonProperty("keys_count") Long keysCount,
        @JsonProperty("users_count") Long usersCount,
        // Slice 2b: server-resolved set/effective/ceiling per metric (null outside the roster listing).
        // The reserved column reads THIS — never a client-side min (M-EFFECTIVE-FROM-SERVER).
        @JsonProperty("effective_limits") io.illg.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits
) {
    /** Single-entity view (create/update/get) — no list counts, no effective. */
    public static OrganizationResponse from(Organization org) {
        return from(org, null, null, null, null);
    }

    /** Roster-row view — carries the batched child counts + the server-resolved effective limits. */
    public static OrganizationResponse from(Organization org, Long appsCount, Long keysCount, Long usersCount,
                                            io.illg.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits) {
        return new OrganizationResponse(org.getId(), org.getName(), org.getMaxBudget(),
                org.getRpmLimit(), org.getTpmLimit(), org.getConcurrencyLimit(),
                org.getBudgetWindow(), org.getStatus(), org.getCreatedAt(), appsCount, keysCount, usersCount,
                effectiveLimits);
    }
}
