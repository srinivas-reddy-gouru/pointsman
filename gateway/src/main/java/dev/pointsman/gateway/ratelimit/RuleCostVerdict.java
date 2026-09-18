package dev.pointsman.gateway.ratelimit;

/**
 * The rule side's cost decision, carried from the attempt-time atomic reservation into the
 * per-attempt budget gate (THE FLIP). UNSPOKEN means no cost rule resolved for this request -
 * config-derived limits like the default key project no rows - and the column gate keeps
 * deciding there: absence is non-comparability, not disagreement.
 *
 * <p>FENCED means a gating cost counter is not trusted - its Redis epoch is missing, from another
 * process lifetime or generation, or the counter itself was lost - so no balance can be proved and
 * the request refuses {@code 503 budget_recovering} whatever the failure mode says (budget recovery
 * design 4.1, 4.6, decision D4). Distinct from UNSPOKEN with a store error: the store answered, and
 * its answer is that the balance it holds cannot be believed.
 */
public enum RuleCostVerdict {
    UNSPOKEN, ADMIT, REFUSE, FENCED,
    /** Slice S3: the reservation was made and its durable ADMITTED record could not be written. Refuses
     *  {@code 503 accounting_unavailable} before any dispatch, whatever the failure mode; the reservation is refunded
     *  through the ordinary seam and its PREPARED rows are kept for recovery. */
    UNRECORDED
}
