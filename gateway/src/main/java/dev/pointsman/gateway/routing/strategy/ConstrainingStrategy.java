package dev.pointsman.gateway.routing.strategy;

import java.util.List;

/**
 * A {@link RoutingStrategy} whose decisions carry a {@link RouteConstraint}. The router asks for the constraint
 * BEFORE family preference and session affinity run, so neither can keep a candidate the strategy would forbid,
 * and hands the same constraint to the fallback ladder.
 */
public interface ConstrainingStrategy extends RoutingStrategy {

    /**
     * The boundary for this request over the already-filtered {@code candidates}. Must not throw and must stay
     * local (no network, database or learner call). Never null: a strategy with nothing to constrain does not
     * implement this interface.
     */
    RouteConstraint constraintFor(RoutingContext context, List<RouteCandidate> candidates);

    /**
     * Chooses within the boundary the router ALREADY fixed for this request (review 17 Oct 2026, F1): one request is
     * judged against one boundary - the one its shortcuts and its ladder use - never against a second read of state
     * that may have changed in between. Default: {@link #select}, for a strategy whose boundary cannot change.
     */
    default RoutingDecision selectWithin(RoutingContext context, List<RouteCandidate> candidates,
                                         RouteConstraint constraint) {
        return select(context, candidates);
    }
}
