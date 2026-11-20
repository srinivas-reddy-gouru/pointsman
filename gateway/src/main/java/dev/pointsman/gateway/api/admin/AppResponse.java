package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.identity.AccountStatus;
import dev.pointsman.gateway.identity.App;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/** Workspace (app) view returned by the admin API — mirrors {@link OrganizationResponse}. */
public record AppResponse(
        UUID id,
        @JsonProperty("org_id") UUID orgId,
        String name,
        @JsonProperty("max_budget") BigDecimal maxBudget,
        @JsonProperty("budget_window") dev.pointsman.gateway.tenancy.BudgetReset budgetWindow,
        AccountStatus status,
        @JsonProperty("created_at") Instant createdAt,
        // batched per-page child counts (null outside the list). Slice 1b makes users_count live.
        @JsonProperty("keys_count") Long keysCount,
        @JsonProperty("users_count") Long usersCount,
        // Slice 2b: server-resolved set/effective per metric (null outside the apps listing). M-EFFECTIVE-FROM-SERVER.
        @JsonProperty("effective_limits") dev.pointsman.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits,
        // Slice 3c: the rollup's as-of-consistent spend triple (null = no rollup row this window).
        @JsonProperty("rollup") dev.pointsman.gateway.tenancy.BudgetRollupReader.RollupView rollup
) {
    /** Single-entity view (create/get) — no list counts, no effective, no rollup. */
    public static AppResponse from(App app, dev.pointsman.gateway.identity.LimitRuleReads.LimitValues own) {
        return from(app, own, null, null, null, null);
    }

    /** List-row view (Slice 2b) — counts + effective limits; no rollup (pre-3c callers). */
    public static AppResponse from(App app, dev.pointsman.gateway.identity.LimitRuleReads.LimitValues own, Long keysCount, Long usersCount,
                                   dev.pointsman.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits) {
        return from(app, own, keysCount, usersCount, effectiveLimits, null);
    }

    /** List-row view (Slice 3c) — counts + effective limits + the rollup spend triple. */
    public static AppResponse from(App app, dev.pointsman.gateway.identity.LimitRuleReads.LimitValues own, Long keysCount, Long usersCount,
                                   dev.pointsman.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits,
                                   dev.pointsman.gateway.tenancy.BudgetRollupReader.RollupView rollup) {
        return new AppResponse(app.getId(), app.getOrgId(), app.getName(), own.budget(),
                own.window(), app.getStatus(), app.getCreatedAt(), keysCount, usersCount,
                effectiveLimits, rollup);
    }
}
