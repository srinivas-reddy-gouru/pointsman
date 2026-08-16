package dev.pointsman.gateway.core.limit;

/**
 * What happens when a rule's budget is reached. THE LADDER IS COMPLETE - every action stored is
 * honoured: {@code BLOCK} refuses; {@code WARN} counts and emits without refusing;
 * {@code THROTTLE} derives a wait from the counter's own refill, holds once inside the caller's
 * concurrency slot, and re-attempts fresh; {@code DEGRADE} falls to the model its rule names -
 * the substitute re-enters the decision, single hop; {@code HALT_SESSION} refuses AND persists
 * a credential-scoped halt marker against the session value, for exactly the rule's duration.
 * The write-path and boot refusals that guarded unimplemented values retired with the last rung
 * - their job ended when nothing was left to refuse.
 */
public enum LimitAction {
    WARN, THROTTLE, DEGRADE, BLOCK, HALT_SESSION;

    /**
     * May this action PERSIST once tripped (making an {@code action_duration} meaningful)?
     * {@code WARN} is an event, not a state - it fires and is over, so a duration on it is
     * rejected at construction rather than stored as a value nothing could honour.
     */
    public boolean canPersist() {
        return this != WARN;
    }
}
