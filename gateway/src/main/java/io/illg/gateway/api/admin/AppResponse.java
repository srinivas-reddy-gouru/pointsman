package io.illg.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.illg.gateway.identity.AccountStatus;
import io.illg.gateway.identity.App;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Workspace (app) view returned by the admin API — mirrors {@link OrganizationResponse}. */
public record AppResponse(
        UUID id,
        @JsonProperty("org_id") UUID orgId,
        String name,
        @JsonProperty("max_budget") BigDecimal maxBudget,
        @JsonProperty("budget_window") io.illg.gateway.tenancy.BudgetReset budgetWindow,
        AccountStatus status,
        @JsonProperty("created_at") Instant createdAt,
        // batched per-page child counts (null outside the list). Slice 1b makes users_count live.
        @JsonProperty("keys_count") Long keysCount,
        @JsonProperty("users_count") Long usersCount,
        // Slice 2b: server-resolved set/effective per metric (null outside the apps listing). M-EFFECTIVE-FROM-SERVER.
        @JsonProperty("effective_limits") io.illg.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits
) {
    /** Single-entity view (create/get) — no list counts, no effective. */
    public static AppResponse from(App app) {
        return from(app, null, null, null);
    }

    /** List-row view — carries the batched keys + users counts + the server-resolved effective limits. */
    public static AppResponse from(App app, Long keysCount, Long usersCount,
                                   io.illg.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits) {
        return new AppResponse(app.getId(), app.getOrgId(), app.getName(), app.getMaxBudget(),
                app.getBudgetWindow(), app.getStatus(), app.getCreatedAt(), keysCount, usersCount, effectiveLimits);
    }
}
