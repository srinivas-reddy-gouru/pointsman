package dev.pointsman.gateway.routing.bandit;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The R3 LAYERED reward (docs/bandit-routing-research.md §R3) — a small set of independently
 * computed components, each normalized to [0,1], composed over the components ACTUALLY PRESENT:
 *
 * <pre>reward = Σ(weight_i × component_i) / Σ(weight_i)   over present components</pre>
 *
 * A missing component is absent from numerator AND denominator — never imputed as zero (that
 * would punish every request that merely lacks a signal). Layer 1 (latency, length sanity)
 * guarantees a valid reward on every successful request; explicit feedback and judge scores
 * refine it when present; Layer-2 implicit signals and format compliance are defined-but-absent
 * until their signals become observable (see the research doc's as-implemented table).
 *
 * <h2>The hard-failure floor</h2>
 * A failed request (provider 5xx / timeout / exhausted chain) rewards {@code 0.0} outright —
 * an OVERRIDE, not a weighted term, so a fast error can never score well on latency.
 *
 * <h2>Cost — relative to the alternatives, never raw dollars</h2>
 * {@code cost_score = 1 − (cost − min)/(max − min)} over the HYPOTHETICAL costs of the
 * decision-time candidate set at this request's actual token counts (the FrugalGPT knob:
 * "expensive relative to what was on the table" penalizes; the tenant's cost-weight tunes how
 * much). One candidate or a degenerate range → the component is absent. This replaced the old
 * sliding-window cost percentile.
 *
 * <p>The composed [0,1] scalar feeds R1's Agrawal–Goyal binarization unchanged.
 */
@Component
public class RewardComputer {

    /** Everything observable about a served request at reward time (nullable = signal absent). */
    public record RewardSignals(boolean failed, long latencyMs, String finishReason,
                                Integer promptTokens, Integer completionTokens,
                                double costUsd, List<Double> candidateCosts,
                                Double explicitScore, Double judgeScore) {

        public static RewardSignals failure() {
            return new RewardSignals(true, 0, null, null, null, 0.0, null, null, null);
        }
    }

    /** The composed reward plus the per-component breakdown R2 logs (acceptance 7). */
    public record RewardBreakdown(double reward, Map<String, Double> components) { }

    private final RewardProperties props;

    public RewardComputer(RewardProperties props) {
        this.props = props;
    }

    /** The configured weight of one component for one tenant - what a LATE signal must carry
     *  on the wire, since it cannot be composed with the signals that already left. */
    public double weightFor(String tenant, String component) {
        return props.weightFor(tenant, component);
    }

    /** Composes the reward for {@code tenant} from the present components. */
    public RewardBreakdown compute(RewardSignals s, String tenant) {
        Map<String, Double> components = new LinkedHashMap<>();

        // ── the hard-failure floor: dominates everything, not a weighted term ──
        if (s.failed()) {
            components.put(RewardProperties.ERROR_PENALTY, 0.0);
            return new RewardBreakdown(0.0, components);
        }

        // ── Layer 1: always-available automatic signals ──
        long target = props.latencyTargetMs();
        components.put(RewardProperties.LATENCY,
                clamp01(1.0 - (double) (s.latencyMs() - target) / target));

        if (s.completionTokens() != null) {
            components.put(RewardProperties.LENGTH,
                    lengthSanity(s.promptTokens(), s.completionTokens(), s.finishReason()));
        }

        // ── cost: relative to the decision-time candidate set (absent without alternatives) ──
        if (s.candidateCosts() != null && s.candidateCosts().size() >= 2) {
            double min = s.candidateCosts().stream().mapToDouble(Double::doubleValue).min().orElse(0);
            double max = s.candidateCosts().stream().mapToDouble(Double::doubleValue).max().orElse(0);
            if (max - min > 1e-12) {
                components.put(RewardProperties.COST, clamp01(1.0 - (s.costUsd() - min) / (max - min)));
            }
        }

        // ── Layers 3/4: present only when the signal exists ──
        if (s.explicitScore() != null) {
            components.put(RewardProperties.EXPLICIT, clamp01(s.explicitScore()));
        }
        if (s.judgeScore() != null) {
            components.put(RewardProperties.JUDGE, clamp01(s.judgeScore()));
        }

        // ── composition over PRESENT components only ──
        double weightedSum = 0.0;
        double weightSum = 0.0;
        for (Map.Entry<String, Double> c : components.entrySet()) {
            double weight = RewardProperties.COST.equals(c.getKey())
                    ? props.costWeightFor(tenant)
                    : props.weightFor(tenant, c.getKey());
            weightedSum += weight * c.getValue();
            weightSum += weight;
        }
        double reward = weightSum > 0 ? weightedSum / weightSum : 0.5;
        return new RewardBreakdown(clamp01(reward), components);
    }

    /** Empty → 0; truncated → 0.3; absurdly long vs the prompt → 0.5; sane → 1. */
    private static double lengthSanity(Integer promptTokens, int completionTokens, String finishReason) {
        if (completionTokens == 0) {
            return 0.0;
        }
        if ("length".equals(finishReason)) {
            return 0.3;
        }
        int prompt = promptTokens == null ? 1 : Math.max(1, promptTokens);
        if (completionTokens > 40L * prompt) {
            return 0.5;
        }
        return 1.0;
    }

    private static double clamp01(double v) {
        return Math.min(1.0, Math.max(0.0, v));
    }
}
