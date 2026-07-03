package io.illg.gateway.routing.strategy;

import java.util.UUID;

/**
 * The outcome of a {@link RoutingStrategy}: the chosen {@link RouteCandidate}, the strategy that chose
 * it, and a unique {@code decisionId}.
 *
 * <p>The {@code decisionId} is what later correlates an asynchronous <em>reward</em> (latency, cost,
 * quality / user feedback) back to this decision so a learning strategy can update the arm it picked —
 * the mechanism behind build-plan invariant&nbsp;#6. Every decision carries one, even from static
 * strategies, so the request path is uniform; only learning strategies act on the reward.
 *
 * @param candidate   the deployment selected
 * @param decisionId  unique id used to attribute a later reward to this decision
 * @param strategy    the name of the strategy that made the choice (for metrics/audit)
 * @param samplingKey the learner key the decision sampled under ({@code "{tenant}:{taskType}"}) —
 *                    set by the bandit so its reward can self-describe; null for static strategies
 */
public record RoutingDecision(RouteCandidate candidate, String decisionId, String strategy,
                              String samplingKey) {

    /** Static-strategy shape: no sampling key. */
    public RoutingDecision(RouteCandidate candidate, String decisionId, String strategy) {
        this(candidate, decisionId, strategy, null);
    }

    /** Builds a decision with a freshly generated {@code decisionId}. */
    public static RoutingDecision of(RouteCandidate candidate, String strategy) {
        return new RoutingDecision(candidate, UUID.randomUUID().toString(), strategy);
    }
}
