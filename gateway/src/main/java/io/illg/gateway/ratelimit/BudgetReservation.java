package io.illg.gateway.ratelimit;

import java.math.BigDecimal;

/**
 * A budget reservation. Two admission paths, distinguished by {@link #validatedViaLedger()}:
 * <ul>
 *   <li><b>Redis path</b> (normal) — an {@code acquireReserving} of the estimated cost, reconciled to the
 *       real cost via {@link #reconcile};</li>
 *   <li><b>Ledger path</b> (fail-closed) — the Redis counter was down, so admission was validated against
 *       the durable ledger ({@link BudgetOracle}); there is no Redis counter to reconcile, so
 *       {@link #reconcile} is a no-op (the async {@code usage_events} write is the record of truth here).</li>
 * </ul>
 */
public final class BudgetReservation {

    private final RateLimiter limiter;
    private final AcquireOutcome outcome;   // null on the ledger (fail-closed) path
    private final boolean ledgerAdmitted;

    private BudgetReservation(RateLimiter limiter, AcquireOutcome outcome, boolean ledgerAdmitted) {
        this.limiter = limiter;
        this.outcome = outcome;
        this.ledgerAdmitted = ledgerAdmitted;
    }

    static BudgetReservation viaRedis(RateLimiter limiter, AcquireOutcome outcome) {
        return new BudgetReservation(limiter, outcome, false);
    }

    static BudgetReservation viaLedger(boolean admitted) {
        return new BudgetReservation(null, null, admitted);
    }

    /**
     * Slice ③ (S4): budget enforcement moved to the per-attempt {@link BudgetGate} inside the ladder, so
     * the up-front {@code admit()} no longer reserves budget — it carries this admitted no-op (reconcile /
     * release do nothing; the gate owns the counter). Keeps the lease's shape unchanged.
     */
    static BudgetReservation noOp() {
        return new BudgetReservation(null, null, true);
    }

    public boolean allowed() {
        return outcome != null ? outcome.allowed() : ledgerAdmitted;
    }

    public boolean validatedViaLedger() {
        return outcome == null;
    }

    /**
     * Correct the Redis budget counter to the real cost. <b>Guarded no-op</b> on the ledger (fail-closed)
     * path — {@code outcome} is null, there is no Redis counter to adjust; the durable {@code usage_events}
     * write is the record of truth there — and on a denial. Safe to call unconditionally after the provider
     * call; never NPEs on a ledger-path reservation.
     */
    public void reconcile(BigDecimal actualCost) {
        if (outcome != null) {
            limiter.reconcile(outcome, BudgetDimension.toMicros(actualCost));
        }
    }

    /** The scope that denied on the Redis path, or {@code "budget"} for a ledger-path (fail-closed) denial. */
    public String rejectedScope() {
        return outcome != null ? outcome.result().rejectedScope() : "budget";
    }

    /** Fully release the reservation (cross-dimension rollback). No-op on the ledger path or a denial. */
    public void release() {
        if (outcome != null) {
            limiter.release(outcome);
        }
    }
}
