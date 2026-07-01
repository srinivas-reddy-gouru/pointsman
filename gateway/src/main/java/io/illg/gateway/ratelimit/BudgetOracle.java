package io.illg.gateway.ratelimit;

import io.illg.gateway.identity.IdentityBundle;

import java.math.BigDecimal;

/**
 * The fail-closed validator for {@link BudgetDimension}: when the Redis budget counter is unavailable, the
 * gateway must not let spend run unbounded, so it validates against the <b>durable ledger</b> instead of
 * failing open. This is the seam for that read — a concrete adapter over {@code LedgerSpendCounter}
 * (summing {@code usage_events}) binds at the controller cutover, once the ledger carries org/app/user
 * columns. Kept an interface so the budget dimension's fail-closed logic is testable in isolation.
 */
public interface BudgetOracle {

    /**
     * Whether {@code bundle} is still under its budget cap if {@code additionalCost} were charged, read
     * against the durable ledger. Implementations that cannot reach the ledger either must return
     * {@code false} (hard fail-closed — deny when neither Redis nor the ledger is available).
     */
    boolean withinBudget(IdentityBundle bundle, String model, BigDecimal additionalCost);
}
