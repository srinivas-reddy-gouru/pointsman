package io.illg.gateway.routing.strategy;

import io.illg.gateway.routing.DeploymentRegistry;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.OptionalDouble;

/**
 * Latency-based load balancing: routes to the candidate with the lowest rolling (EWMA) latency, read
 * from the {@link DeploymentRegistry}.
 *
 * <h2>Cold-start / recovery probing</h2>
 * <p>A candidate with no latency sample yet is <b>probed first</b> — selected ahead of any measured one
 * — so every deployment earns a measurement before greedy ranking kicks in. Without this, a pure
 * "lowest latency" rule would never try an unmeasured (new or just-recovered) deployment, and would herd
 * all traffic onto whichever it happened to measure first. Once all candidates are measured, it picks
 * the genuine minimum; ties keep the higher-priority (earlier) candidate.
 */
@Component
public class LatencyStrategy implements RoutingStrategy {

    public static final String NAME = "latency";

    private final DeploymentRegistry registry;

    public LatencyStrategy(DeploymentRegistry registry) {
        this.registry = registry;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates) {
        RouteCandidate best = null;
        double bestMillis = Double.MAX_VALUE;
        for (RouteCandidate candidate : candidates) {
            OptionalDouble latency = registry.latencyMillis(candidate.id());
            if (latency.isEmpty()) {
                return RoutingDecision.of(candidate, NAME);   // unmeasured → probe it to earn a sample
            }
            if (latency.getAsDouble() < bestMillis) {         // strict: ties keep the earlier candidate
                bestMillis = latency.getAsDouble();
                best = candidate;
            }
        }
        // All measured: best is set. (Guard keeps the never-null contract regardless.)
        return RoutingDecision.of(best != null ? best : candidates.get(0), NAME);
    }
}
