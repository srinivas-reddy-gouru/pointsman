package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * The E(r) filter in the one routing filter chain (REQ-S3-02 at the EXECUTION layer): every
 * (re-)derived candidate set — group expansion, concrete-route fallback chains, tier escalation —
 * is narrowed to models that are in A\*, not RETIRED, and satisfy requires(r), via the SAME
 * predicate Gate 2 asserts with ({@link PipelineContext#eligible}; one implementation, REQ-REG-02).
 * This is what keeps the EXISTING failure-fallback chain inside the contract (the Bifrost
 * property): a chain hop can never land outside E(r) because out-of-set candidates were never in
 * the chain.
 *
 * <p>Order 10 — capability/correctness runs before budget (20) and health (30), per the
 * {@link RouteFilter} convention. Null pipeline (legacy/unit callers) passes through: enforcement
 * is a property of the HTTP pipeline, which always supplies the context.
 */
@Component
public class CapabilityFilter implements RouteFilter {

    @Override
    public String name() {
        return "capability";
    }

    @Override
    public int order() {
        return 10;
    }

    @Override
    public List<RouteCandidate> apply(List<RouteCandidate> candidates, RouteContext context) {
        PipelineContext pipeline = context.pipeline();
        if (pipeline == null) {
            return candidates;
        }
        return candidates.stream()
                .filter(c -> pipeline.eligible(c.model()))
                .toList();
    }
}
