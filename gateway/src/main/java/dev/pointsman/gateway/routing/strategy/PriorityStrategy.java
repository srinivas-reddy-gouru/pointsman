package dev.pointsman.gateway.routing.strategy;

import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Deterministic strategy: always picks the first (highest-priority) candidate, falling through to the
 * next only via the {@code ModelRouter}'s fallback chain on a retryable failure. This is the
 * predictable "failover-order" behaviour and the safe default building block.
 */
@Component
public class PriorityStrategy implements RoutingStrategy {

    public static final String NAME = "priority";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates) {
        return RoutingDecision.of(candidates.get(0), NAME);
    }
}
