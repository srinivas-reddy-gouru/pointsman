package io.illg.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.illg.gateway.identity.AccountStatus;
import io.illg.gateway.identity.User;
import io.illg.gateway.tenancy.BudgetReset;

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
        @JsonProperty("effective_limits") io.illg.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits
) {
    /** Single-entity view (create/get) — no list count, no effective. */
    public static HierarchyUserResponse from(User u) {
        return from(u, null, null);
    }

    /** List-row view — carries the batched keys count + the server-resolved effective limits. */
    public static HierarchyUserResponse from(User u, Long keysCount,
                                             io.illg.gateway.identity.LimitClamp.EffectiveLimits effectiveLimits) {
        return new HierarchyUserResponse(u.getId(), u.getOrgId(), u.getAppId(), u.getEmail(),
                u.getStatus(), u.getCreatedAt(), u.getRpmLimit(), u.getTpmLimit(), u.getMaxBudget(),
                u.getConcurrencyLimit(), u.getBudgetWindow(), keysCount, effectiveLimits);
    }
}
