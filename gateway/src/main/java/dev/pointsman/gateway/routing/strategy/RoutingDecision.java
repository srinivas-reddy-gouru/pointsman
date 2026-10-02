package dev.pointsman.gateway.routing.strategy;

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
 * @param provenance  HOW the bandit decided (WP3 1c): {@code "posterior"} = sampled from published
 *                    posteriors for the key; {@code "uniform_prior"} = flat Beta(1,1) because no
 *                    snapshot/key was published (cold start or blind learner). Null for static
 *                    strategies. Rides to metrics, logs, and the reward wire so a degraded decision
 *                    never masquerades as a learned one.
 */
public record RoutingDecision(RouteCandidate candidate, String decisionId, String strategy,
                              String samplingKey, String provenance,
                              /** The context a learning strategy decided with (F03); null for
                               *  the static strategies, which have none. */
                              DecisionContext context,
                              /** The destination boundary every later choice for this request must
                               *  respect (affinity, family preference, ladder hops). Null for every
                               *  strategy except {@code quality-guarded}: null = unconstrained, the
                               *  router's pre-existing behaviour exactly. */
                              RouteConstraint constraint) {

    /** Pre-constraint shape (every strategy but quality-guarded). */
    public RoutingDecision(RouteCandidate candidate, String decisionId, String strategy,
                           String samplingKey, String provenance, DecisionContext context) {
        this(candidate, decisionId, strategy, samplingKey, provenance, context, null);
    }

    /** The same decision with a constraint attached (or replaced). */
    public RoutingDecision withConstraint(RouteConstraint constraint) {
        return new RoutingDecision(candidate, decisionId, strategy, samplingKey, provenance, context, constraint);
    }

    /** Pre-F03 learning shape: no decision context. */
    public RoutingDecision(RouteCandidate candidate, String decisionId, String strategy,
                           String samplingKey, String provenance) {
        this(candidate, decisionId, strategy, samplingKey, provenance, null);
    }

    /** Bandit shape without provenance (pre-1c call sites). */
    public RoutingDecision(RouteCandidate candidate, String decisionId, String strategy,
                           String samplingKey) {
        this(candidate, decisionId, strategy, samplingKey, null, null);
    }

    /** Static-strategy shape: no sampling key, no provenance. */
    public RoutingDecision(RouteCandidate candidate, String decisionId, String strategy) {
        this(candidate, decisionId, strategy, null, null, null);
    }

    /** Builds a decision with a freshly generated {@code decisionId}. */
    public static RoutingDecision of(RouteCandidate candidate, String strategy) {
        return new RoutingDecision(candidate, UUID.randomUUID().toString(), strategy);
    }
}
