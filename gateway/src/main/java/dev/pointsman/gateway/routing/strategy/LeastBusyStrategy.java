package dev.pointsman.gateway.routing.strategy;

import dev.pointsman.gateway.routing.DeploymentRegistry;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Least-busy load balancing: routes to the candidate with the fewest in-flight requests, read live from
 * the {@link DeploymentRegistry}. This naturally drains away from a slow/stalled deployment (its
 * in-flight count climbs as responses back up) without needing latency data — the classic answer to
 * heterogeneous backends.
 *
 * <p>Ties keep the higher-priority (earlier) candidate, so at zero load it behaves like {@code priority}.
 */
@Component
public class LeastBusyStrategy implements RoutingStrategy {

    public static final String NAME = "least-busy";

    private final DeploymentRegistry registry;

    public LeastBusyStrategy(DeploymentRegistry registry) {
        this.registry = registry;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates) {
        RouteCandidate best = candidates.get(0);
        int fewest = registry.inFlight(best.id());
        for (RouteCandidate candidate : candidates) {
            int inFlight = registry.inFlight(candidate.id());
            if (inFlight < fewest) {   // strict: ties keep the earlier (higher-priority) candidate
                fewest = inFlight;
                best = candidate;
            }
        }
        return RoutingDecision.of(best, NAME);
    }
}
