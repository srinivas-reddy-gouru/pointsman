package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.identity.IdentityBundle;

import java.math.BigDecimal;
import java.util.Optional;

/**
 * The fail-closed validator for {@link BudgetDimension}: when the Redis budget counter is unavailable, the
 * gateway must not let spend run unbounded, so it validates against the <b>durable ledger</b> instead of
 * failing open. This is the seam for that read — the concrete {@code LedgerBudgetOracle}
 * (summing {@code usage_events}) binds at the controller cutover, once the ledger carries org/app/user
 * columns. Kept an interface so the budget dimension's fail-closed logic is testable in isolation.
 *
 * <p>Slice ③ (S4): also the source for the <b>affordability filter's</b> best-effort remaining-balance
 * read ({@link #tightestRemaining}). The filter only avoids obviously-doomed picks; the atomic reserve is
 * the real gate (REQ-S4-02), so a ledger read that lags the live Redis counter by the async reconcile is
 * acceptable here — it errs optimistic, and B-1's reserve-race fallback catches the difference.
 */
public interface BudgetOracle {

    /**
     * Whether {@code bundle} is still under its budget cap if {@code additionalCost} were charged, read
     * against the durable ledger. Implementations that cannot reach the ledger either must return
     * {@code false} (hard fail-closed — deny when neither Redis nor the ledger is available).
     */
    boolean withinBudget(IdentityBundle bundle, dev.pointsman.gateway.core.scope.ScopePath path,
                        String model, BigDecimal additionalCost);

    /**
     * The tightest remaining budget across the bundle's capped levels (key/user/app/org) for the current
     * window — the most-restrictive level wins, the allow-list intersection rule applied to money
     * (REQ-S4-01). {@link Optional#empty()} means NO level has a budget cap (unlimited — the filter is a
     * no-op). Floored at zero (a level already over cap reads as $0 remaining, never negative).
     */
    default Optional<BigDecimal> tightestRemaining(IdentityBundle bundle,
                                                   dev.pointsman.gateway.core.scope.ScopePath path) {
        return Optional.empty();   // conservative default: unlimited (no filtering) for non-ledger impls
    }
}
