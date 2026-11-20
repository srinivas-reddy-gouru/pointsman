package dev.pointsman.gateway.quality.cascade;

/**
 * The bounded cascade's terminal states: one closed vocabulary for the metric label, the disclosure header, the refusal
 * reason and the log line. Two are releases; every other one is a refusal and releases nothing.
 *
 * <pre>
 *   PRIMARY answered (tenant-billed, held, never written)
 *     verify(primary) ── ACCEPT ──────────────────────────────────────────────► PRIMARY_ACCEPTED
 *                    ── throws ──────────────────────────────────────────────► VERIFIER_FAILED
 *                    ── REJECT/ABSTAIN, primary was the baseline ────────────► NO_ESCALATION
 *                    ── REJECT/ABSTAIN ─► escalation admission
 *                         target outside this caller's A* / capability / context ► ESCALATION_NOT_ELIGIBLE
 *                         provider missing / unhealthy / row changed since admission ► ESCALATION_UNAVAILABLE
 *                         no output cap anywhere ────────────────────────────► ESCALATION_UNBOUNDED
 *                         outside the supported cost contract (adapter, form, pricing) ► ESCALATION_UNSUPPORTED
 *                         upper bound above max-stage-micros ─────────────────► ESCALATION_OVER_CEILING
 *                         operator account refuses the reservation ───────────► ESCALATION_UNFUNDED
 *                       ESCALATION answered (operator-billed, held)  /  failed ► ESCALATION_FAILED
 *                         output guardrails (a block propagates as the guardrail's own 4xx)
 *                         verify(escalation) ── ACCEPT ───────────────────────► ESCALATED_ACCEPTED
 *                                            ── REJECT ───────────────────────► FINAL_REJECTED
 *                                            ── ABSTAIN ──────────────────────► FINAL_ABSTAINED
 *                                            ── throws ───────────────────────► VERIFIER_FAILED
 * </pre>
 *
 * There is no edge back into the machine: at most two provider stages, by construction rather than by a counter.
 */
public enum CascadeOutcome {
    PRIMARY_ACCEPTED,
    ESCALATED_ACCEPTED,
    VERIFIER_FAILED,
    NO_ESCALATION,
    /** The baseline is outside what THIS caller may use for THIS request (A*, lifecycle, capability, context). */
    ESCALATION_NOT_ELIGIBLE,
    ESCALATION_UNAVAILABLE,
    ESCALATION_UNBOUNDED,
    /** The escalation is outside the narrow supported cost contract (adapter, request form or pricing; C5). */
    ESCALATION_UNSUPPORTED,
    ESCALATION_OVER_CEILING,
    ESCALATION_UNFUNDED,
    ESCALATION_FAILED,
    FINAL_REJECTED,
    FINAL_ABSTAINED;

    public boolean released() {
        return this == PRIMARY_ACCEPTED || this == ESCALATED_ACCEPTED;
    }

    public String token() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
