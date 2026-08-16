package dev.pointsman.gateway.routing.strategy;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Deterministic-rotation strategy: hands successive requests to successive candidates in turn. A
 * single shared counter keeps the rotation even; {@code Math.floorMod} keeps the index valid as
 * candidate lists vary in size between requests.
 */
@Component
public class RoundRobinStrategy implements RoutingStrategy {

    public static final String NAME = "round-robin";

    private final AtomicInteger counter = new AtomicInteger();

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates) {
        int index = Math.floorMod(counter.getAndIncrement(), candidates.size());
        return RoutingDecision.of(candidates.get(index), NAME);
    }
}
