package io.illg.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.illg.gateway.identity.IdentityAdminService.LimitSpec;
import io.illg.gateway.tenancy.BudgetReset;

import java.math.BigDecimal;

/**
 * Slice 2a — the shared body for the hierarchy limit PUTs ({@code /apps|/users|/keys/{id}/limits}). Same
 * five-field shape as the org-limits editor (P5a): {@code null} field = "no limit at this level" (inherit
 * the parent), enforced restrict-only by {@code LimitClamp} before the write. {@code budget_window} is
 * accepted for org/app/user; the key path ignores it (a key carries no window — the window comes from a
 * parent at enforcement time).
 */
public record LimitsRequest(
        @JsonProperty("rpm_limit") Integer rpmLimit,
        @JsonProperty("tpm_limit") Integer tpmLimit,
        @JsonProperty("max_budget") BigDecimal maxBudget,
        @JsonProperty("concurrency_limit") Integer concurrencyLimit,
        @JsonProperty("budget_window") BudgetReset budgetWindow) {

    public LimitSpec toSpec() {
        return new LimitSpec(rpmLimit, tpmLimit, maxBudget, concurrencyLimit, budgetWindow);
    }
}
