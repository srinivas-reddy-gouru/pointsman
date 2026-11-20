package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.routing.strategy.RouteCandidate;

/**
 * When the router may send a request AGAIN after a send the provider received and answered with an error (successor of gb3,
 * owner decision of 13 November 2026: "make repeat sends a deliberate policy"). The rules around it are fixed in
 * {@link ModelRouter}: a send proven never to have left (NOT_SENT) is always retried and failed over; a send whose
 * delivery is unknown is never repeated (502 upstream_outcome_unknown); a hop that sends nothing (cooling, budget, an open
 * breaker) is not a repeat. This interface decides only the remaining case, an OBSERVED provider error.
 *
 * <p>A repeat is permitted only where the adapter has evidence that the provider rejected the request BEFORE executing it,
 * or a qualified same-provider idempotency guarantee applies to the next send. An HTTP status alone establishes neither.
 * No adapter declares such evidence today and no provider has a qualified idempotency guarantee, so
 * {@link #EVIDENCE_ONLY} - the production policy - permits nothing: the provider's mapped error goes to the caller.
 * There is no configuration switch; a different policy is a code change with its own evidence and tests.
 */
public interface RepeatPolicy {

    /**
     * Whether the request may be sent to {@code next} after {@code failed} received it and answered with {@code failure}.
     * Called only for an observed provider error. {@code next} is null when the ladder has no further rung: the question
     * is then whether this failure permits a repeat at all - if it does, the walk ends as an exhausted ladder (the
     * structured 503, as before); if not, the provider's own mapped error goes to the caller.
     */
    boolean permitsRepeat(RouteCandidate failed, RouteCandidate next, Throwable failure);

    /** Production: no adapter evidence and no qualified idempotency guarantee exist, so no repeat. */
    RepeatPolicy EVIDENCE_ONLY = (failed, next, failure) -> false;
}
