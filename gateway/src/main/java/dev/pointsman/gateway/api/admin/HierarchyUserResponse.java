package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.identity.AccountStatus;
import dev.pointsman.gateway.identity.User;
import dev.pointsman.gateway.tenancy.BudgetReset;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * Slice 1b — a limit-bearing hierarchy USER (organizations → apps → users → api_keys), NOT an
 * {@code admin_accounts} console login. Mirrors {@link AppResponse}: identity + status + parents +
 * the batched keys-count, plus the five limit columns as READ-ONLY context (Slice 2 makes them
 * editable). {@code email} is nullable (a service account may have none).
 */
public record HierarchyUserResponse(
        UUID id,
        @JsonProperty("org_id") UUID orgId,
        @JsonProperty("app_id") UUID appId,
        String email,
        AccountStatus status,
        @JsonProperty("created_at") Instant createdAt,
        // view-only limit context (Slice 2 edits these)
        @JsonProperty("rpm_limit") Integer rpmLimit,
        @JsonProperty("tpm_limit") Integer tpmLimit,
        @JsonProperty("max_budget") BigDecimal maxBudget,
        @JsonProperty("concurrency_limit") Integer concurrencyLimit,
        @JsonProperty("budget_window") BudgetReset budgetWindow,
        // batched keys-count (null outside the list)
        @JsonProperty("keys_count") Long keysCount,
        // Slice 2b: server-resolved set/effective per metric (null outside the users listing). M-EFFECTIVE-FROM-SERVER.
        @JsonProperty("effective_limits") dev.pointsman.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits,
        // Slice 3c: the rollup's as-of-consistent spend triple (null = no rollup row this window).
        @JsonProperty("rollup") dev.pointsman.gateway.tenancy.BudgetRollupReader.RollupView rollup
) {
    /** Single-entity view (create/get) — no list count, no effective, no rollup. */
    public static HierarchyUserResponse from(User u, dev.pointsman.gateway.identity.LimitRuleReads.LimitValues own) {
        return from(u, own, null, null, null);
    }

    /** List-row view (Slice 2b) — keys count + effective limits; no rollup (pre-3c callers). */
    public static HierarchyUserResponse from(User u, dev.pointsman.gateway.identity.LimitRuleReads.LimitValues own, Long keysCount,
                                             dev.pointsman.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits) {
        return from(u, own, keysCount, effectiveLimits, null);
    }

    /** List-row view (Slice 3c) — keys count + effective limits + the rollup spend triple. */
    public static HierarchyUserResponse from(User u, dev.pointsman.gateway.identity.LimitRuleReads.LimitValues own, Long keysCount,
                                             dev.pointsman.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits,
                                             dev.pointsman.gateway.tenancy.BudgetRollupReader.RollupView rollup) {
        return new HierarchyUserResponse(u.getId(), u.getOrgId(), u.getAppId(), u.getEmail(),
                u.getStatus(), u.getCreatedAt(), own.rpm(), own.tpm(), own.budget(),
                u.getConcurrencyLimit(), own.window(), keysCount, effectiveLimits, rollup);
    }
}
