package dev.pointsman.gateway.routing.strategy;

/**
 * A destination boundary a strategy attaches to its {@link RoutingDecision} and the router enforces on EVERY
 * later choice for the same request: family preference, session affinity and each fallback-ladder hop.
 *
 * <p>Introduced for {@code quality-guarded} routing, whose promise is that no answer is served by a model outside
 * the qualified set (or the declared baseline chain) - a promise a strategy alone cannot keep, because the
 * ladder can leave the group (rungs 2, 3, 6 search the registry; 4 and 5 move to neighbouring groups) and
 * affinity decides before the strategy runs. Every pre-existing strategy returns no constraint, and a null
 * constraint leaves the router's behaviour exactly as it was.
 *
 * <p>Implementations must be immutable and cheap: {@link #permits} runs per ladder candidate on the request
 * path and must not touch the network, the database or a learner.
 */
public interface RouteConstraint {

    /** Whether the router may serve this request from {@code candidate}. */
    boolean permits(RouteCandidate candidate);

    /** A short, bounded, non-tenant label for metrics and logs (e.g. {@code quality-guarded}). */
    String label();

    /**
     * The action probability the decision log may record for {@code decision}, or null when the MARGINAL probability
     * of the whole policy choosing that action is not known. Never a branch-conditional probability posing as the
     * marginal. Default: deterministic (1.0).
     */
    default Double loggedPropensity(RoutingDecision decision) {
        return 1.0;
    }

    /** What an off-policy evaluator needs to reconstruct the choice (branch, branch probability, candidate set,
     *  snapshot identity), or null. Logged as the decision record's context. */
    default java.util.Map<String, Object> decisionRecord(RoutingDecision decision) {
        return null;
    }

    /**
     * The tenant the decision log attributes this constrained decision to, or null (16 Oct 2026). A tenant reads only
     * its own rows, so a decision made FOR a tenant that is logged without one is invisible to it.
     */
    default String loggedTenant() {
        return null;
    }
}
