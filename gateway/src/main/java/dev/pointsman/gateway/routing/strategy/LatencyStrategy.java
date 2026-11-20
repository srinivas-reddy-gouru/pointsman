package dev.pointsman.gateway.routing.strategy;

import dev.pointsman.gateway.routing.DeploymentRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Latency-based load balancing using the <b>Peak EWMA</b> algorithm (Finagle / Twitter RPC),
 * extended with a configurable buffer zone.
 *
 * <h2>Algorithm</h2>
 * <ol>
 *   <li><b>Cold-start probe</b> — any unmeasured candidate is returned immediately so every
 *       deployment earns a latency sample before scoring kicks in.</li>
 *   <li><b>Peak EWMA score</b> — {@code score = ewmaLatency × (1 + inFlight)}.
 *       Folding in-flight count into the score naturally penalises an overloaded provider even
 *       when its EWMA is still fast, solving both pile-on <em>and</em> queue-depth build-up in one
 *       formula.</li>
 *   <li><b>Buffer zone</b> — a candidate pool is built from all deployments whose score falls
 *       within {@code minScore + minScore × latencyBufferMultiplier} (default 1.5 → "within 250%
 *       of the best score"). This prevents all traffic herding onto the single winner when scores
 *       are close.</li>
 *   <li><b>Random pick</b> from the pool — spreads load across roughly-equivalent candidates while
 *       still excluding genuinely slow or congested ones.</li>
 * </ol>
 *
 * <h2>Configuration</h2>
 * <pre>
 * pointsman.routing.latency-buffer-multiplier: 1.5   # default; raise to spread more, lower to be stricter
 * </pre>
 */
@Component
public class LatencyStrategy implements RoutingStrategy {

    public static final String NAME = "latency-based";

    private final DeploymentRegistry registry;
    private final double bufferMultiplier;

    public LatencyStrategy(DeploymentRegistry registry,
                           @Value("${pointsman.routing.latency-buffer-multiplier:1.5}") double bufferMultiplier) {
        this.registry        = registry;
        this.bufferMultiplier = bufferMultiplier;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates) {
        // Step 1 — cold-start probe: return the first unmeasured candidate immediately.
        for (RouteCandidate c : candidates) {
            if (registry.latencyMillis(c.id()).isEmpty()) {
                return RoutingDecision.of(c, NAME);
            }
        }

        // Step 2 — Peak EWMA: score = ewmaLatency × (1 + inFlight)
        double minScore = candidates.stream()
                .mapToDouble(this::peakScore)
                .min()
                .orElse(0);

        // Step 3 — buffer zone: admit all candidates within (minScore × bufferMultiplier) of the best
        double threshold = minScore + minScore * bufferMultiplier;
        List<RouteCandidate> pool = candidates.stream()
                .filter(c -> peakScore(c) <= threshold)
                .toList();

        // Step 4 — random pick from the pool
        return RoutingDecision.of(pool.get(ThreadLocalRandom.current().nextInt(pool.size())), NAME);
    }

    /** Peak EWMA score — lower is better. Unmeasured candidates score MAX_VALUE (cold-start guard). */
    private double peakScore(RouteCandidate c) {
        double latency = registry.latencyMillis(c.id()).orElse(Double.MAX_VALUE);
        return latency * (1 + registry.inFlight(c.id()));
    }
}
