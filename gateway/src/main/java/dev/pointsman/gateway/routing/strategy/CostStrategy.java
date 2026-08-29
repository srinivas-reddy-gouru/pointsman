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
 * <h2>0 is free; null is UNDECLARED, and they are not the same</h2>
 * {@code nz()} at the pricing chokepoint turns a null rate into zero, so an unpriced model used to
 * rank cheapest - and because this strategy is deterministic, it took 100 percent of the group's
 * traffic. That is the filed {@code nz()} finding arriving at a different gate, and here it is
 * total capture rather than distortion.
 *
 * <p>The admin door already draws the line: it refuses enabling a null-priced model while budget
 * enforcement is on, telling the operator to "set explicit rates (0 for a deliberately free
 * model)". So a deliberately free local deployment declares {@code 0} and still wins on cost; an
 * undeclared one is not a cost answer at all and is DROPPED from selection.
 *
 * <p><b>Dropped, not refused.</b> Every other narrowing in this gateway degrades rather than fails
 * - the health filter falls back to the full candidate list rather than returning none - and
 * refusing the request would punish a caller for an operator's config gap while another candidate
 * could have served. When NO candidate is priced there is no cost answer to give: the strategy says
 * so loudly and behaves like {@code priority}, which is also what its tie-break already does.
 * Exclusions are counted ({@code pointsman.routing.unpriced_excluded}, tagged by model), because
 * silent narrowing is how the original defect survived.
 *
 * <p>Ties keep the higher-priority (earlier) candidate.
 */
@Component
public class CostStrategy implements RoutingStrategy {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(CostStrategy.class);

    public static final String NAME = "cost-based";

    /** Nominal call used purely to turn per-1k rates into one comparable number; cancels out in ranking. */
    private static final int NOMINAL_TOKENS = 1000;

    private final ModelRegistry registry;
    private final io.micrometer.core.instrument.MeterRegistry meters;
    /** State-change-loud: the all-unpriced WARN fires on entering that state, not per request. */
    private final java.util.concurrent.atomic.AtomicBoolean pricelessWarned =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    public CostStrategy(ModelRegistry registry, io.micrometer.core.instrument.MeterRegistry meters) {
        this.registry = registry;
        this.meters = meters;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public RoutingDecision select(RoutingContext context, List<RouteCandidate> allCandidates) {
        List<RouteCandidate> candidates = priceable(allCandidates);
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

    /**
     * Whether this candidate has a DECLARED price. Reads the entry's raw rates rather than the
     * composed cost, because the composed cost cannot tell 0 from null - that collapse is the
     * defect. A model absent from the registry entirely is also undeclared.
     */
    private boolean isPriced(RouteCandidate candidate) {
        var entry = registry.snapshot().entry(candidate.model());
        return entry != null && entry.inputPer1k() != null && entry.outputPer1k() != null;
    }

    /** The priceable candidates, or the original list when none are - counted either way. */
    private List<RouteCandidate> priceable(List<RouteCandidate> candidates) {
        List<RouteCandidate> priced = new java.util.ArrayList<>(candidates.size());
        for (RouteCandidate candidate : candidates) {
            if (isPriced(candidate)) {
                priced.add(candidate);
            } else if (meters != null) {
                io.micrometer.core.instrument.Counter.builder("pointsman.routing.unpriced_excluded")
                        .tag("model", candidate.model())
                        .description("Candidates dropped from cost-based selection for having no "
                                + "declared price - undeclared is not free, and a deterministic "
                                + "strategy would give one 100 percent of the group's traffic")
                        .register(meters)
                        .increment();
            }
        }
        if (priced.isEmpty()) {
            if (pricelessWarned.compareAndSet(false, true)) {
                log.warn("[cost] no candidate in this group has a declared price, so there is no "
                        + "cost ranking to make - serving the first candidate (priority order). "
                        + "Set explicit rates (0 for a deliberately free model). Candidates: {}",
                        candidates.stream().map(RouteCandidate::id).toList());
            }
            return candidates;
        }
        pricelessWarned.set(false);
        return priced;
    }
}
