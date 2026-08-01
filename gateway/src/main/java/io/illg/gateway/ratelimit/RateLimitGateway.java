package io.illg.gateway.ratelimit;

import io.illg.gateway.identity.IdentityBundle;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Composes the rate-limit dimensions into one admission decision, in order:
 * <b>RPM → concurrency admit → TPM reserve → budget reserve</b>. ({@code allowed_models} is enforced by the
 * caller <em>before</em> this — it's a 403, not a 429.)
 *
 * <h2>RPM counts the attempt; the rest are reservations</h2>
 * RPM is a volume / retry-storm throttle: once its increment lands it <b>sticks</b>, even if a later
 * dimension denies. A client hammering a maxed-out concurrency limit must still burn RPM — otherwise RPM
 * stops defending against the very retry storm it exists to stop (every rejected attempt would be
 * refunded, giving unlimited attempts). So RPM is <b>never rolled back</b> and is not in the lease (the
 * request is counted once, regardless of outcome).
 *
 * <p>Concurrency, TPM, and budget are resource <b>reservations</b>: holding a slot or reserving
 * tokens/spend for a request that is ultimately rejected is wrong, so on any denial every reservation
 * acquired so far this request is released — most-recent first, and <b>best-effort</b> (one throwing
 * release cannot strand the others). Concretely: if concurrency denies, RPM sticks and nothing else was
 * held; if budget denies, RPM sticks while the concurrency slot and the TPM reserve are released.
 *
 * <p>On success returns a {@link RateLimitLease} (the held concurrency slot + the TPM/budget reservations)
 * for the caller to {@code reconcile} to real usage and {@code release} after the provider call.
 */
@Component
@ConditionalOnProperty(name = "illg.redis.enabled", havingValue = "true")
public class RateLimitGateway {

    private static final Logger log = LoggerFactory.getLogger(RateLimitGateway.class);

    private final RpmDimension rpm;
    private final ConcurrencyDimension concurrency;
    private final TpmDimension tpm;
    private final BudgetDimension budget;

    public RateLimitGateway(RpmDimension rpm, ConcurrencyDimension concurrency,
                            TpmDimension tpm, BudgetDimension budget) {
        this.rpm = rpm;
        this.concurrency = concurrency;
        this.tpm = tpm;
        this.budget = budget;
    }

    /** Rate, concurrency and token limits count the SCOPE'S TOTAL (one counter per scope per
     *  metric - see {@link RateLimiter#scopesFor} for the ruling), so no model or request type
     *  rides through here; budget's model stays on ITS path only (the ledger oracle needs it). */
    public Admission admit(IdentityBundle bundle,
                           long estimatedTokens, BigDecimal estimatedCost, String requestId) {
        Deque<Runnable> rollback = new ArrayDeque<>(3);   // reservations only — RPM sticks, never rolled back
        long rpmRemaining = Long.MAX_VALUE;   // unlimited / not-yet-computed until an RPM scope reports
        long tpmRemaining = Long.MAX_VALUE;

        RpmHold rpmHold = rpm.acquire(bundle);
        if (!rpmHold.allowed()) {
            return deny("rpm", rpmHold.rejectedScope(), rollback, 0, tpmRemaining);   // rpm fired → 0 remaining
        }
        rpmRemaining = rpmHold.remaining();
        // RPM is an attempt counter: it STICKS on any downstream denial (retry-storm defense). Not pushed.

        ConcurrencySlot slot = concurrency.admit(bundle, requestId);
        if (!slot.allowed()) {
            return deny("concurrency", slot.rejectedScope(), rollback, rpmRemaining, tpmRemaining);
        }
        rollback.push(slot::release);

        TpmReservation tpmRes = tpm.reserve(bundle, estimatedTokens);
        if (!tpmRes.allowed()) {
            return deny("tpm", tpmRes.rejectedScope(), rollback, rpmRemaining, 0);   // tpm fired → 0 remaining
        }
        tpmRemaining = tpmRes.remaining();
        rollback.push(tpmRes::release);

        // Slice ③ (S4): budget is NO LONGER reserved up-front. Enforcement moved to the per-attempt
        // BudgetGate inside the ladder (the reserve is the gate, applied against the picked model's price
        // — REQ-S4-02). The lease carries an admitted no-op budget so its shape and reconcile flow are
        // unchanged; the gate owns the counter. {@code estimatedCost} is retained on the signature for
        // callers/headers but no longer drives an up-front reserve.
        BudgetReservation budgetRes = BudgetReservation.noOp();

        return Admission.admitted(new RateLimitLease(slot, tpmRes, budgetRes), rpmRemaining, tpmRemaining);
    }

    private Admission deny(String dimension, String scope, Deque<Runnable> rollback,
                           long rpmRemaining, long tpmRemaining) {
        for (Runnable release : rollback) {   // most-recent first; best-effort so one throw can't strand the rest
            try {
                release.run();
            } catch (RuntimeException e) {
                log.warn("Rate-limit rollback release failed (continuing with the remaining releases): {}",
                        e.toString());
            }
        }
        return Admission.denied(dimension, scope, rpmRemaining, tpmRemaining);
    }
}
