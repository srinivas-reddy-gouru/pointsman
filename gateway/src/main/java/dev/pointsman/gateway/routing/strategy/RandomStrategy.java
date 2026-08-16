package dev.pointsman.gateway.routing.strategy;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Stochastic strategy: picks a uniformly random candidate (LiteLLM's "simple-shuffle"). Spreads load
 * with no per-candidate state. Uses {@link ThreadLocalRandom} so it is contention-free under virtual
 * threads.
 */
@Component
public class RandomStrategy implements RoutingStrategy {

    public static final String NAME = "random";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates) {
        int index = ThreadLocalRandom.current().nextInt(candidates.size());
        return RoutingDecision.of(candidates.get(index), NAME);
    }
}
