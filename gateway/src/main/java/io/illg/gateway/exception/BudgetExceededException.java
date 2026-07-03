package io.illg.gateway.exception;

import java.math.BigDecimal;

/**
 * HTTP 402 — the virtual key has reached its budget for the current period.
 *
 * <p>Raised by the data-plane limit check (Week 4 step 6) before any provider call, when the key's
 * recorded spend in the current window has met or exceeded its {@code budget_usd}. It is a hard stop,
 * not a transient error, so the router never falls through to another provider.
 */
public class BudgetExceededException extends GatewayException {

    /**
     * @param scope where the cap sits — e.g. {@code "API key"} or {@code "tenant"} — so the caller
     *              can tell whether their own key or the whole tenant is out of budget
     */
    public BudgetExceededException(BigDecimal budgetUsd, BigDecimal spentUsd, String scope) {
        super(
            "Budget of $" + budgetUsd.toPlainString() + " reached for this " + scope
                + " (spent $" + spentUsd.toPlainString() + "). Requests are paused until the budget "
                + "resets or is raised.",
            null, null, 402, "budget_exceeded", ErrorCodes.BUDGET_EXCEEDED, null);
    }

    private BudgetExceededException(String message) {
        super(message, null, null, 402, "budget_exceeded", ErrorCodes.BUDGET_EXCEEDED, null);
    }

    /** Raised when every candidate in a model group has reached its per-model budget (nothing to reroute to). */
    public static BudgetExceededException allCandidatesExhausted(String group) {
        return new BudgetExceededException(
            "Every model in group '" + group + "' has reached its budget. Raise a model budget or "
                + "wait for the window to reset.");
    }

    @Override
    public boolean isRetryable() {
        return false;
    }
}
