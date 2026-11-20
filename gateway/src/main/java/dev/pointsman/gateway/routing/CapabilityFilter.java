package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.exception.ContextWindowExceededException;
import dev.pointsman.gateway.exception.ModelCapabilityException;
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
        List<RouteCandidate> eligible = candidates.stream()
                .filter(c -> pipeline.eligible(c.model()))
                .toList();
        if (eligible.isEmpty() && !candidates.isEmpty()) {
            throw refusal(candidates, context, pipeline);
        }
        return eligible;
    }

    /**
     * An emptied set is a refusal, never an empty list: no strategy can choose from nothing, and every sibling
     * correctness filter already refuses this way. This filter ties with {@link ConstraintFilter} at order 10 and
     * runs FIRST (ties keep bean registration order), and it applies the same context rule through
     * {@link PipelineContext#eligible}, so a request whose prompt fits but whose prompt + max_tokens does not used
     * to leave here as an empty list that the constraint filter had nothing left to refuse, and the strategy then
     * indexed it: a 502 in place of the documented 422 {@code context_length_exceeded}.
     */
    private static RuntimeException refusal(List<RouteCandidate> candidates, RouteContext context,
                                            PipelineContext pipeline) {
        // The window decides when it is what stopped a candidate that was otherwise eligible. Candidates outside A*
        // (a target group also carries the configured provider fallbacks) were never the caller's to have.
        List<RouteCandidate> windowBound = candidates.stream()
                .filter(c -> pipeline.failsOnlyOnContext(c.model()))
                .toList();
        if (!windowBound.isEmpty()) {
            int largest = windowBound.stream()
                    .map(c -> pipeline.snapshot().models().get(c.model()))
                    .mapToInt(e -> e == null || e.contextWindow() == null ? 0 : e.contextWindow())
                    .max().orElse(0);
            int estimated = (int) Math.min(Integer.MAX_VALUE, pipeline.requirements().contextFloor());
            return new ContextWindowExceededException(context.groupName(), estimated, largest);
        }
        // Deliberately no per-model reasons: which models sit outside the caller's allowed set is not the caller's to
        // learn from an error body. The typed 422 lets a tier escalate exactly as a modality gap does.
        return new ModelCapabilityException("eligibility for this request", context.groupName());
    }
}
