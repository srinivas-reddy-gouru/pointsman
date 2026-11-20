package dev.pointsman.gateway.registry;

/**
 * The provider-mirror lifecycle state machine of a registry model (V11 {@code models.lifecycle}).
 * Monotonic — {@code ACTIVE → LEGACY → DEPRECATED → RETIRED} — enforced at admin write time
 * (REQ-REG-03): a model never un-retires; a fresh row starts a fresh id.
 *
 * <p>Orthogonal to {@code enabled}: {@code enabled=false} is the operator kill-switch (drops the
 * model from serviceability immediately, no successor semantics); lifecycle is the PROVIDER's
 * state, interpreted at request time through the snapshot — allow-list rows are never mutated by
 * lifecycle events (invariant 7).
 */
public enum Lifecycle {
    ACTIVE,
    LEGACY,
    /** Still functional until retirement; kept in A*, flagged for stage-7 deprioritization. */
    DEPRECATED,
    /** Never served (invariant 2). Resolves through its one-hop successor edge, or drops from A*. */
    RETIRED;

    /** Monotonic order for the write-time check: a transition may only move forward (or stay). */
    public boolean canTransitionTo(Lifecycle next) {
        return next.ordinal() >= this.ordinal();
    }
}
