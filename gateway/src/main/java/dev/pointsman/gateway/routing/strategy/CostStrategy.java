package dev.pointsman.gateway.routing.strategy;

import dev.pointsman.gateway.registry.ModelRegistry;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;

/**
 * Cost-based load balancing: always routes to the cheapest candidate in the group, by configured
 * token price. Comparable cost is the blended {@code $/1k} rate ({@code inputPer1k + outputPer1k}),
 * obtained from the registry snapshot for a nominal 1k-in / 1k-out call — so the ranking reuses the
 * exact pricing logic budgets use, with no token counts needed up front.
 *
 * <p>A model with no configured rate reads as {@code 0} (free) — which is the right answer for a local
 * deployment (e.g. Ollama) and an operator-config reminder for anything else. Ties keep the
 * higher-priority (earlier) candidate.
 */
@Component
public class CostStrategy implements RoutingStrategy {

    public static final String NAME = "cost-based";

    /** Nominal call used purely to turn per-1k rates into one comparable number; cancels out in ranking. */
    private static final int NOMINAL_TOKENS = 1000;

    private final ModelRegistry registry;

    public CostStrategy(ModelRegistry registry) {
        this.registry = registry;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates) {
        RouteCandidate cheapest = candidates.get(0);
        BigDecimal best = costOf(cheapest);
        for (RouteCandidate candidate : candidates) {
            BigDecimal cost = costOf(candidate);
            if (cost.compareTo(best) < 0) {   // strict: ties keep the earlier (higher-priority) candidate
                best = cost;
                cheapest = candidate;
            }
        }
        return RoutingDecision.of(cheapest, NAME);
    }

    private BigDecimal costOf(RouteCandidate candidate) {
        return registry.snapshot().cost(candidate.model(), NOMINAL_TOKENS, NOMINAL_TOKENS);
    }
}
