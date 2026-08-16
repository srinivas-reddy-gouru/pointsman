package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.identity.IdentityAdminService.LimitSpec;
import dev.pointsman.gateway.tenancy.BudgetReset;

import java.math.BigDecimal;

/**
 * Slice 2a — the shared body for the hierarchy limit PUTs ({@code /apps|/users|/keys/{id}/limits}).
 * {@code null} field = "no limit at this level" (inherit the parent), enforced restrict-only by
 * {@code LimitClamp} before the write. {@code budget_window} is kept on the wire ONLY so a present value
 * can be rejected loudly (V21: the per-level window is reserved and never read — the engine budget window
 * is global). Jackson would silently drop an unknown field; a named field lets the service return the
 * honest 400 instead of a 200 that does nothing.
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
