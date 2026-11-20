package dev.pointsman.gateway.routing.strategy;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Stochastic strategy weighted by each candidate's {@link RouteCandidate#weight()}: a candidate with
 * weight 7 receives ~7× the traffic of one with weight 1. This is the A/B-split and gradual-rollout
 * primitive (e.g. 90/10 between a stable and a new model), and — being safe and deterministic in
 * aggregate — the recommended default strategy and the pre-committed bandit-abort fallback.
 */
@Component
public class WeightedRandomStrategy implements RoutingStrategy {

    public static final String NAME = "weighted-random";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates) {
        int totalWeight = candidates.stream().mapToInt(RouteCandidate::weight).sum();
        int target = ThreadLocalRandom.current().nextInt(totalWeight);
        int cumulative = 0;
        for (RouteCandidate candidate : candidates) {
            cumulative += candidate.weight();
            if (target < cumulative) {
                return RoutingDecision.of(candidate, NAME);
            }
        }
        // Unreachable (target < totalWeight), but never throw — fall back to the first candidate.
        return RoutingDecision.of(candidates.get(0), NAME);
    }
}
