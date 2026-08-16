package dev.pointsman.gateway.ratelimit;

/**
 * The rule side's cost decision, carried from the attempt-time atomic reservation into the
 * per-attempt budget gate (THE FLIP). UNSPOKEN means no cost rule resolved for this request -
 * config-derived limits like the default key project no rows - and the column gate keeps
 * deciding there: absence is non-comparability, not disagreement.
 */
public enum RuleCostVerdict {
    UNSPOKEN, ADMIT, REFUSE
}
