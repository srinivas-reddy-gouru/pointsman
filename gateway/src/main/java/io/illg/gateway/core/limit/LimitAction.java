package io.illg.gateway.core.limit;

/**
 * What happens when a rule's budget is reached. The record keeps the FULL vocabulary; the engine
 * reads the rungs that have semantics ({@link #isImplemented()}).
 */
public enum LimitAction {
    WARN, THROTTLE, DEGRADE, BLOCK, HALT_SESSION;

    /**
     * Does the engine honour this action today? {@code BLOCK} refuses; {@code WARN} counts and
     * emits without refusing; {@code THROTTLE} derives a wait from the counter's own refill,
     * holds once inside the caller's concurrency slot, and re-attempts fresh. The remaining two
     * each wait on an open ruling - DEGRADE needs a fallback policy (which model over-budget
     * traffic falls to), HALT_SESSION needs sessions to exist (no session attribute is carried
     * yet). They must NOT silently become BLOCK: stricter than asked is safe, but a control that
     * accepts a value and does not honour it is the exact defect the lying-controls audit spent
     * six commits removing - so the write path ({@code LimitRuleEntity.fromDomain}) and the
     * snapshot load refuse them by name instead.
     */
    public boolean isImplemented() {
        return this == WARN || this == THROTTLE || this == BLOCK;
    }

    /**
     * May this action PERSIST once tripped (making an {@code action_duration} meaningful)?
     * {@code WARN} is an event, not a state - it fires and is over, so a duration on it is
     * rejected at construction rather than stored as a value nothing could honour.
     */
    public boolean canPersist() {
        return this != WARN;
    }
}
