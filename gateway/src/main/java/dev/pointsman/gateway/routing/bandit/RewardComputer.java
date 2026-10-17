package dev.pointsman.gateway.routing.bandit;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The R3 LAYERED reward (docs/project/research/bandit-routing-research.md §R3) — a small set of independently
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
 *
 * <h2>Two compositions, one default (see {@link RewardComposition})</h2>
 * Everything above describes {@link RewardComposition#ADDITIVE}, which is the default and stays
 * the default until measurement says otherwise. {@link RewardComposition#RATE} keeps every
 * component's definition, range and weight and changes only how they combine: quality composes
 * the numerator, latency and relative cost lengthen a service cycle in the denominator, so
 * quality cannot be outvoted by speed and price. The choice is
 * {@code pointsman.bandit.composition.active}, it rides the sampling key, and posteriors trained
 * under the two shapes never mix. The per-component values this class RECORDS are identical
 * under both - only the scalar differs - so {@code reward_components} stays comparable across
 * the flip.
 */
@Component
public class RewardComputer {

    /** Everything observable about a served request at reward time (nullable = signal absent). */
    public record RewardSignals(boolean failed, long latencyMs, String finishReason,
                                Integer promptTokens, Integer completionTokens,
                                double costUsd, List<Double> candidateCosts,
                                Double explicitScore, Double judgeScore,
                                boolean wroteCache) {

        /** Pre-cache-awareness shape - every caller that has no cache-write signal to give. */
        public RewardSignals(boolean failed, long latencyMs, String finishReason,
                             Integer promptTokens, Integer completionTokens,
                             double costUsd, List<Double> candidateCosts,
                             Double explicitScore, Double judgeScore) {
            this(failed, latencyMs, finishReason, promptTokens, completionTokens, costUsd,
                    candidateCosts, explicitScore, judgeScore, false);
        }

        public static RewardSignals failure() {
            return new RewardSignals(true, 0, null, null, null, 0.0, null, null, null);
        }
    }

    /**
     * The composed reward plus the per-component breakdown R2 logs (acceptance 7).
     *
     * <p>{@code present} is false ONLY under {@link RewardComposition#RATE} when no quality
     * component was observed at all: a rate whose numerator was never measured is not a number,
     * and both available fillings are dishonest (0.0 punishes a missing signal, 0.5 invents an
     * observation). The caller delivers nothing and counts it. The components map is still
     * populated, so the absence is inspectable rather than blank.
     */
    public record RewardBreakdown(double reward, Map<String, Double> components, boolean present) {

        /** The ordinary shape: a reward that exists. */
        public RewardBreakdown(double reward, Map<String, Double> components) {
            this(reward, components, true);
        }
    }

    private final RewardProperties props;
    /** Which shape composes the scalar. Never null - {@link RewardComposition#ADDITIVE} is the
     *  default and the constructors below are the only place that is decided for an absent value. */
    private final RewardComposition composition;

    @org.springframework.beans.factory.annotation.Autowired
    public RewardComputer(RewardProperties props, RewardCompositionProperties composition) {
        this(props, composition == null ? RewardComposition.ADDITIVE : composition.active());
    }

    /** The default-composition shape - every call site that predates the switch. */
    public RewardComputer(RewardProperties props) {
        this(props, RewardComposition.ADDITIVE);
    }

    public RewardComputer(RewardProperties props, RewardComposition composition) {
        this.props = props;
        this.composition = composition == null ? RewardComposition.ADDITIVE : composition;
    }

    /** The shape this computer composes with - what the sampling key must be tagged with. */
    public RewardComposition composition() {
        return composition;
    }

    /** The configured weight of one component for one tenant - what a LATE signal must carry
     *  on the wire, since it cannot be composed with the signals that already left. */
    public double weightFor(String tenant, String component) {
        return props.weightFor(tenant, component);
    }

    /** The components a ts2 context can carry, plus the late rating: every weight a recomposition may read. */
    private static final List<String> CONTEXT_WEIGHTED = List.of(RewardProperties.LATENCY, RewardProperties.LENGTH,
            RewardProperties.COST, RewardProperties.EXPLICIT, RewardProperties.JUDGE);

    /**
     * ts2 (accountable-learning contract, section 3): the weights IN FORCE for {@code tenant}, for every component a
     * reward context can carry and for the rating that may revise it later. The learner recomposes a late rating from
     * these, frozen in the context, never from configuration read when the rating arrives.
     */
    public Map<String, Double> contextWeights(String tenant) {
        Map<String, Double> weights = new LinkedHashMap<>();
        for (String c : CONTEXT_WEIGHTED) {
            weights.put(c, weightOf(c, tenant));
        }
        return weights;
    }

    /** The task's quality preference in force - frozen into a ts2 context. */
    public double qualityPreferenceFor(String taskType) {
        return props.qualityPreferenceFor(taskType);
    }

    /** The latency target in force - RATE's reference cycle, frozen into a ts2 context. */
    public long latencyTargetMs() {
        return props.latencyTargetMs();
    }

    /**
     * Why a successful request's breakdown has no cost component, in the closed vocabulary a ts2 context carries; null
     * when it has one. The precedence mirrors {@link #compute}: a cache write stands the term down first, then too few
     * PRICED alternatives, then a range with no spread. ({@code unknown_price}, {@code no_usage} and
     * {@code invalid_usage} are decided by the caller, which withholds the costs.)
     */
    public static String costAbsentReason(RewardSignals s, RewardBreakdown breakdown) {
        if (breakdown.components().containsKey(RewardProperties.COST)) {
            return null;
        }
        if (s.wroteCache()) {
            return "cache_write";
        }
        if (s.candidateCosts() == null || s.candidateCosts().size() < 2) {
            return "no_alternatives";
        }
        return "degenerate_range";
    }

    /** Pre-preference arity: no task type in hand, the global preference applies. */
    public RewardBreakdown compute(RewardSignals s, String tenant) {
        return compute(s, tenant, null);
    }

    /**
     * The weight a LATE explicit-feedback observation carries against the request-time
     * observations (weight 1 each), derived from the task's quality preference as p/(1-p):
     * on fully-rated traffic the posterior's quality share converges to p. At the pre-knob
     * default (explicit weight 3.0) this is exactly p = 0.75 - the formula generalizes the
     * constant it replaces. Clamped at 99 so p = 1.0 stays finite ("only quality matters"
     * saturates rather than overflows).
     */
    public double lateExplicitWeight(String taskType) {
        double p = props.qualityPreferenceFor(taskType);
        return Math.min(99.0, p / Math.max(1e-9, 1.0 - p));
    }

    /** Composes the reward for {@code tenant} from the present components. */
    public RewardBreakdown compute(RewardSignals s, String tenant, String taskType) {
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
        //
        // RULING 2: A REQUEST THAT WROTE A CACHE ENTRY CONTRIBUTES NO COST SIGNAL.
        // A cache write is billed at a PREMIUM over base input - it is an investment the caller
        // pays once so the next turns are cheap. Reward is scoped to ONE decision, so the learner
        // would see the investment and never the return, and would learn to avoid cache-writing
        // models: precisely backwards, since that is the cheapest long-run behaviour available.
        //
        // The three options were penalise it (teaches the wrong thing), price the write at base
        // input (a made-up number that makes the ledger and the reward disagree while hiding the
        // problem), or omit the component. Omission is the honest one, and this class already
        // composes over PRESENT components only - a missing signal is absent from numerator AND
        // denominator, never imputed as zero. That machinery exists for exactly this.
        //
        // The cost: a cache-writing request teaches the learner nothing about cost. That is
        // CORRECT - it genuinely carries no single-request cost information, because its cost is
        // an amortisation the reward horizon cannot see. Every other component still scores it.
        //
        // DELIBERATE DIVERGENCE, and it will look like a bug: the LEDGER records the real, higher
        // cost of this request; the REWARD omits it. Both are right. See the matching note at the
        // ledger write in ChatCompletionsController.
        //
        // Cache READS are unaffected and score normally - genuinely cheaper on this request with
        // no amortisation involved, which is the cost signal the learner has never had.
        if (!s.wroteCache() && s.candidateCosts() != null && s.candidateCosts().size() >= 2) {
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
        return composition == RewardComposition.RATE
                ? rate(components, s, tenant)
                : additive(components, tenant, taskType);
    }

    /**
     * The shipped shape, under the one operator knob (2026-09-01 ruling): the components
     * partition into the ANSWER side and the CONSUMPTION side - the same total partition
     * {@link RewardProperties#CONSUMPTION_COMPONENTS} that RATE uses, ruled once - and the
     * task's quality preference p weights the sides: reward = p x answerMean + (1-p) x
     * consumptionMean, each side an internally-weighted mean over its PRESENT components.
     * The per-component weights survive as ratios WITHIN a side (implementation detail, no
     * longer operator surface), and the absent-component rule survives by construction: a
     * side with nothing present contributes neither numerator nor denominator, so an
     * efficiency-only request composes identically at every preference and quality is never
     * imputed. Linear in p, therefore monotone - the property the four raw weights could
     * not offer and the pin holds.
     */
    private RewardBreakdown additive(Map<String, Double> components, String tenant, String taskType) {
        double answerWeighted = 0.0, answerWeight = 0.0;
        double consWeighted = 0.0, consWeight = 0.0;
        for (Map.Entry<String, Double> c : components.entrySet()) {
            double weight = weightOf(c.getKey(), tenant);
            if (RewardProperties.CONSUMPTION_COMPONENTS.contains(c.getKey())) {
                consWeighted += weight * c.getValue();
                consWeight += weight;
            } else {
                answerWeighted += weight * c.getValue();
                answerWeight += weight;
            }
        }
        double reward;
        if (answerWeight > 0 && consWeight > 0) {
            double p = props.qualityPreferenceFor(taskType);
            reward = p * (answerWeighted / answerWeight) + (1.0 - p) * (consWeighted / consWeight);
        } else if (answerWeight > 0) {
            reward = answerWeighted / answerWeight;
        } else if (consWeight > 0) {
            reward = consWeighted / consWeight;
        } else {
            reward = 0.5;
        }
        return new RewardBreakdown(clamp01(reward), components);
    }

    /**
     * Quality per service cycle (see {@link RewardComposition#RATE}):
     *
     * <pre>reward = quality / (1 + latency/L_ref + cost_exchange * relative_cost)</pre>
     *
     * <b>The numerator</b> is the weighted mean over the QUALITY-BEARING components present -
     * the same weights, the same present-only rule, the same per-tenant overrides. Nothing about
     * how a component is measured changes; only which side of the bar it lands on.
     *
     * <b>The denominator</b> is a service cycle: one accounting unit for the call itself, plus
     * what the call CONSUMED. Time consumes {@code latencyMs / latencyTargetMs} - deliberately
     * the RAW ratio and not the clamped latency score, because a cycle can be arbitrarily long
     * and a 10x-over-budget answer must keep costing more (the score saturates at 2x target and
     * stops discriminating exactly where slowness starts to matter). Money consumes the arm's
     * position in the candidate price range, scaled by the tenant's cost weight, which under this
     * shape reads as RouterBench's willingness-to-pay: at 1.0, the priciest arm on the table
     * costs one extra service cycle. Both terms are non-negative, so the denominator is at least
     * 1 and the reward stays in [0,1] with no clamping to hide a modelling error.
     *
     * <b>The consumption terms are the SAME observations the components map already records</b>,
     * re-read from the signals rather than inverted out of the scores, so the log keeps reporting
     * component values on their published [0,1] scale under both shapes and stays comparable.
     * The cost term is present under exactly the conditions the cost COMPONENT is present, which
     * is how Ruling 2's three omissions carry over without being restated here.
     */
    private RewardBreakdown rate(Map<String, Double> components, RewardSignals s, String tenant) {
        double qualityWeighted = 0.0;
        double qualityWeight = 0.0;
        for (Map.Entry<String, Double> c : components.entrySet()) {
            if (RewardProperties.CONSUMPTION_COMPONENTS.contains(c.getKey())) {
                continue;                       // a consumption; it lengthens the cycle instead
            }
            double weight = weightOf(c.getKey(), tenant);
            qualityWeighted += weight * c.getValue();
            qualityWeight += weight;
        }
        if (qualityWeight <= 0) {
            // No quality observation at all. Absent, not zero and not neutral - see RewardBreakdown.
            return new RewardBreakdown(0.0, components, false);
        }
        double quality = qualityWeighted / qualityWeight;

        double cycle = 1.0 + (double) s.latencyMs() / props.latencyTargetMs();
        Double costScore = components.get(RewardProperties.COST);
        if (costScore != null) {
            // The component is the SCORE (1 = cheapest on the table); the consumption is its
            // complement. Present only when the score is - the omissions ride along untouched.
            cycle += props.costWeightFor(tenant) * (1.0 - costScore);
        }
        return new RewardBreakdown(clamp01(quality / cycle), components);
    }

    private double weightOf(String component, String tenant) {
        return RewardProperties.COST.equals(component)
                ? props.costWeightFor(tenant)
                : props.weightFor(tenant, component);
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
