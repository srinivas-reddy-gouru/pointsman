package io.illg.gateway.core.limit;

/**
 * What happens when a rule's budget is reached. This commit stores WHICH action a rule names and
 * nothing more - the ladder's semantics (throttle shape, degrade targets, halt mechanics) are
 * open design questions that do not shape this record.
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
