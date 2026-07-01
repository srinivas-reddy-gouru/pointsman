package io.illg.gateway.ratelimit;

import java.math.BigDecimal;

/**
 * Held between admission and the end of a request: correct TPM + budget to the real usage, and release the
 * held concurrency slot. RPM is deliberately <b>not</b> here — a request counts as one request regardless
 * of how it ends. {@link #release()} is idempotent (it delegates to the slot's guarded release), so it is
 * safe to wire into <b>both</b> a servlet {@code finally} and a stream {@code doFinally}.
 */
public final class RateLimitLease {

    private final ConcurrencySlot slot;
    private final TpmReservation tpm;
    private final BudgetReservation budget;

    RateLimitLease(ConcurrencySlot slot, TpmReservation tpm, BudgetReservation budget) {
        this.slot = slot;
        this.tpm = tpm;
        this.budget = budget;
    }

    /**
     * Correct TPM + budget to the real usage. Call once the true token count / cost is known; on a failed
     * or aborted provider call pass {@code 0} / {@link BigDecimal#ZERO} to refund the estimate.
     */
    public void reconcile(long actualTokens, BigDecimal actualCost) {
        tpm.reconcile(actualTokens);
        budget.reconcile(actualCost);
    }

    /** Release the held concurrency slot. Idempotent — wire into the {@code finally} AND the {@code doFinally}. */
    public void release() {
        slot.release();
    }
}
