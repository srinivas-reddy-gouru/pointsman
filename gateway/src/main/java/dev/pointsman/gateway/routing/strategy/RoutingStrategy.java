package dev.pointsman.gateway.routing.strategy;

import java.util.List;

/**
 * Chooses which {@link RouteCandidate} should serve a request, from the candidates of a model group.
 *
 * <p>This is the pluggable seam of the routing "strategy ladder" (see {@code docs/project/design/routing-model.md}).
 * Every rung — deterministic ({@code priority}, {@code round-robin}), stochastic
 * ({@code weighted-random}, {@code random}), health/metric-aware ({@code latency}, {@code cost},
 * {@code least-busy}), and learning ({@code thompson}, {@code linucb}) — implements this one interface,
 * so a strategy is selected purely by configuration and the bandit is just one more rung, never forced.
 *
 * <h2>Contract</h2>
 * <ul>
 *   <li>{@code candidates} is non-empty (the caller guarantees it).</li>
 *   <li>Must never return {@code null} and must never throw — on any uncertainty, fall back to the
 *       first (highest-priority) candidate. Routing must not break a request.</li>
 *   <li>The chosen candidate must be one of the supplied {@code candidates}.</li>
 * </ul>
 */
public interface RoutingStrategy {

    /** The configuration name of this strategy, e.g. {@code "weighted-random"}. Unique across strategies. */
    String name();

    /**
     * Selects a candidate for the request.
     *
     * @param context    the request context (model, tenant; request features later)
     * @param candidates the non-empty, ordered list of deployments that can serve the request
     *                   (index 0 is the highest-priority / default)
     * @return the decision, carrying the chosen candidate and a fresh {@code decisionId}
     */
    RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates);
}
