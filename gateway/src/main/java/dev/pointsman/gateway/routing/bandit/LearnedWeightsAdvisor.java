package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The R5 learned-weights override — bandit-as-advisor (docs/project/research/bandit-routing-research.md §R5).
 * A weighted-random group with {@code learned-weights: true} gets its static weights replaced by
 * weights derived from the published Thompson posteriors: weight_i ∝ posterior mean
 * α_i/(α_i+β_i), normalized and scaled to integers — still weighted-random (every arm keeps
 * share; the gentle middle, not winner-take-all).
 *
 * <h2>The confidence gate</h2>
 * The override engages only when EVERY candidate arm has enough evidence: α+β−2 ≥
 * {@code pointsman.bandit.learned-weights.min-pulls} (default 30). Below the gate — or with no
 * snapshot at all (learner down: the 1b fail-static path) — the advisor returns empty and the
 * operator's static weights serve. The degradation ladder's worst case is exactly the original
 * static behavior. (Alternative gate inputs from the authority — credible-interval width, low
 * 1c {@code uniform_pulls} share, which would need publishing into the parameters doc — are
 * documented follow-ups in §R5, not wired.)
 */
@Component
@ConditionalOnProperty(name = "pointsman.bandit.enabled", havingValue = "true")
public class LearnedWeightsAdvisor {

    private static final Logger log = LoggerFactory.getLogger(LearnedWeightsAdvisor.class);
    private static final int WEIGHT_SCALE = 1000;

    private final BanditParametersRegistry parameters;
    private final int minPulls;
    private final Counter engaged;
    private final Counter gatedToStatic;

    public LearnedWeightsAdvisor(BanditParametersRegistry parameters, MeterRegistry meters,
                                 @Value("${pointsman.bandit.learned-weights.min-pulls:30}") int minPulls) {
        this.parameters = parameters;
        this.minPulls = minPulls;
        this.engaged = Counter.builder("gateway.learned_weights.decisions")
                .tag("mode", "learned")
                .description("Decisions served with posterior-derived weights").register(meters);
        this.gatedToStatic = Counter.builder("gateway.learned_weights.decisions")
                .tag("mode", "static")
                .description("Flagged-group decisions that fell back to the operator's static "
                        + "weights (gate failed or learner down)").register(meters);
    }

    /**
     * The key naming a (tenant, taskType) workload in the held parameter document - delegated to
     * the registry so this advisor's lookup and the samplers' lookup can never name a key
     * differently (the composition tag). Exposed because {@code ModelRouter} composes the key for
     * its own call and has no registry of its own; this advisor is the bandit-gated bean it
     * already holds.
     */
    public String samplingKey(String tenant, String taskType) {
        return parameters.samplingKey(tenant, taskType);
    }

    /**
     * Learned candidate weights for the group, or empty when the gate fails / no snapshot —
     * in which case the caller uses the operator's static weights (fail-static).
     */
    public Optional<List<RouteCandidate>> learnedCandidates(String samplingKey,
                                                            List<RouteCandidate> candidates) {
        BanditParameters params = parameters.current();
        if (params == null || !params.hasKey(samplingKey)) {
            gatedToStatic.increment();
            return Optional.empty();                       // learner down / key unpublished
        }
        Map<String, ThompsonSampling.Beta> arms = params.keys().get(samplingKey);
        double[] means = new double[candidates.size()];
        for (int i = 0; i < candidates.size(); i++) {
            ThompsonSampling.Beta beta = arms.get(candidates.get(i).id());
            if (beta == null || beta.alpha() + beta.beta() - 2.0 < minPulls) {
                gatedToStatic.increment();                 // not enough evidence on SOME arm
                return Optional.empty();
            }
            means[i] = beta.alpha() / (beta.alpha() + beta.beta());
        }
        double total = 0.0;
        for (double m : means) {
            total += m;
        }
        List<RouteCandidate> learned = new java.util.ArrayList<>(candidates.size());
        for (int i = 0; i < candidates.size(); i++) {
            RouteCandidate c = candidates.get(i);
            int weight = Math.max(1, (int) Math.round(WEIGHT_SCALE * means[i] / total));
            learned.add(new RouteCandidate(c.id(), c.providerName(), c.model(), weight, c.deprecated()));
        }
        engaged.increment();
        log.debug("[learned-weights] key={} weights={}", samplingKey,
                learned.stream().map(c -> c.id() + "=" + c.weight()).toList());
        return Optional.of(learned);
    }
}
