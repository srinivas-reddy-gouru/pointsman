package io.illg.gateway.tenancy;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * A non-throwing per-model budget check, used by routing to <b>exclude over-budget candidates</b> from
 * a model group so a request reroutes to a comparable model that's still under budget (rather than
 * failing). Complements {@link KeyLimitEnforcer}, which enforces the per-model budget with a 402 for
 * <em>concrete</em>-model requests.
 */
@Component
public class ModelBudgetChecker {

    private final SpendCounter spendCounter;
    private final BudgetProperties budgets;

    public ModelBudgetChecker(SpendCounter spendCounter, BudgetProperties budgets) {
        this.spendCounter = spendCounter;
        this.budgets = budgets;
    }

    /** Whether any per-model budgets are configured at all — lets callers skip per-candidate checks cheaply. */
    public boolean anyModelBudgetsConfigured() {
        return !budgets.models().isEmpty();
    }

    /** True if {@code model} has no per-model budget or is still under it (never throws). */
    public boolean isWithinBudget(String model) {
        BudgetProperties.Budget modelBudget = budgets.forModel(model);
        if (modelBudget == null || modelBudget.amountUsd() == null) {
            return true;
        }
        BigDecimal spent = spendCounter.spent(
                SpendScope.model(model, KeyLimitEnforcer.windowStart(modelBudget.resetOrDefault())));
        return spent.compareTo(modelBudget.amountUsd()) < 0;
    }
}
