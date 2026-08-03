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
     * holds once inside the caller's concurrency slot, and re-attempts fresh; {@code DEGRADE}
     * falls to the model its rule names - the substitute RE-ENTERS the decision, single hop.
     * The last rung waits on an open ruling - HALT_SESSION needs sessions to exist (no session
     * attribute is carried yet). It must NOT silently become BLOCK: stricter than asked is safe,
     * but a control that accepts a value and does not honour it is the exact defect the
     * lying-controls audit spent six commits removing - so the write path
     * ({@code LimitRuleEntity.fromDomain}) and the snapshot load refuse it by name instead.
     */
    public boolean isImplemented() {
        return this != HALT_SESSION;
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
