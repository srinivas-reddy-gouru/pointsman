package dev.pointsman.gateway.routing.bandit;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.util.Map;

/**
 * The R3 per-tenant reward configuration surface (docs/project/research/bandit-routing-research.md §R3): component
 * weights + the cost weight (the explicit quality/cost tradeoff), with per-tenant overrides.
 * Operator-set in yaml for v0.1; a DB-backed per-tenant surface rides the governance work later.
 *
 * <p>Defaults per the authority: error dominates via the FLOOR (not a weight here); latency
 * moderate; explicit high-weight-when-present; judge defined but disabled (it costs money);
 * implicit-layer and format weights reserved for when those signals become observable.
 */
@ConfigurationProperties(prefix = "pointsman.bandit.reward")
public record RewardProperties(
        Long latencyTargetMs,
        Double costWeight,
        Map<String, Double> weights,
        Judge judge,
        Map<String, TenantOverride> tenants,
        /** THE ONE OPERATOR KNOB (2026-09-01 ruling): how much the answer's quality matters
         *  against what the answer consumed, 0.0 (pure efficiency) to 1.0 (pure quality).
         *  The answer-side components share this weight and the consumption side shares the
         *  complement; the per-component weights above become internal ratios WITHIN a side,
         *  implementation detail rather than operator surface. Default 0.3, cost-leaning by
         *  the asymmetry argument: a too-cheap default is noticed and dialed up; a
         *  too-expensive one is a bill nobody can undo. */
        Double qualityPreference,
        /** Per task type overrides, composing over the global value: unset task types use
         *  {@code qualityPreference}. The sampling key already splits beliefs by task type,
         *  so preference-per-task rides machinery that exists - and knowledge-shaped traffic
         *  is where the measured quality spread is widest. */
        Map<String, Double> qualityPreferenceByTask
) {
    /** Pre-knob arity (15 existing constructions): both preference fields default. */
    public RewardProperties(Long latencyTargetMs, Double costWeight, Map<String, Double> weights,
                            Judge judge, Map<String, TenantOverride> tenants) {
        this(latencyTargetMs, costWeight, weights, judge, tenants, null, null);
    }

    public record Judge(Boolean enabled, Double sampleRate) {
        public Judge {
            enabled = enabled != null && enabled;             // off by default — it costs money
            sampleRate = sampleRate == null ? 0.0 : sampleRate;
        }
    }

    public record TenantOverride(Double costWeight, Map<String, Double> weights) { }

    /** Component names — the closed set the composition and the log breakdown share. */
    public static final String LATENCY = "latency";
    public static final String LENGTH = "length";
    public static final String FORMAT = "format";           // reserved: no signal in v0.1
    public static final String EXPLICIT = "explicit";
    public static final String JUDGE = "judge";
    public static final String COST = "cost";
    public static final String ERROR_PENALTY = "error_penalty";
    public static final String REGENERATION = "regeneration";   // reserved: Layer 2 unobservable
    public static final String ACCEPTANCE = "acceptance";       // reserved: Layer 2 unobservable
    public static final String ABANDONMENT = "abandonment";     // reserved: Layer 2 unobservable

    /**
     * The components that measure what a call CONSUMED rather than how good its answer was.
     * Under {@link RewardComposition#ADDITIVE} this set is unused - every component votes in one
     * mean. Under {@link RewardComposition#RATE} it is the partition: these lengthen the service
     * cycle in the denominator, everything else composes the quality numerator.
     *
     * <p>The partition is TOTAL over the closed vocabulary above by design, so a component added
     * later cannot fall through it silently: {@code error_penalty} never reaches a composition
     * (it is a floor override that returns first), and every remaining name - {@code length},
     * {@code format}, {@code explicit}, {@code judge}, and the three reserved Layer-2 behaviour
     * signals - is a statement about the ANSWER and belongs in the numerator.
     */
    public static final java.util.Set<String> CONSUMPTION_COMPONENTS = java.util.Set.of(LATENCY, COST);

    private static final Map<String, Double> DEFAULT_WEIGHTS = Map.of(
            LATENCY, 1.0, LENGTH, 0.5, FORMAT, 1.0, EXPLICIT, 3.0, JUDGE, 1.0,
            REGENERATION, 2.0, ACCEPTANCE, 1.5, ABANDONMENT, 0.5);

    @ConstructorBinding
    public RewardProperties {
        latencyTargetMs = latencyTargetMs == null ? 2000L : latencyTargetMs;
        costWeight = costWeight == null ? 1.0 : costWeight;
        weights = weights == null ? DEFAULT_WEIGHTS : weights;
        judge = judge == null ? new Judge(null, null) : judge;
        tenants = tenants == null ? Map.of() : tenants;
        qualityPreference = qualityPreference == null ? 0.3 : qualityPreference;
        requireUnit("pointsman.bandit.reward.quality-preference", qualityPreference);
        qualityPreferenceByTask = qualityPreferenceByTask == null ? Map.of() : qualityPreferenceByTask;
        qualityPreferenceByTask.forEach((task, v) ->
                requireUnit("pointsman.bandit.reward.quality-preference-by-task." + task, v));
    }

    /** Out-of-range preference refuses at boot, naming the key - never clamped, never ignored. */
    private static void requireUnit(String key, Double v) {
        if (v == null || v.isNaN() || v < 0.0 || v > 1.0) {
            throw new IllegalArgumentException(key + " must be between 0.0 and 1.0, got " + v);
        }
    }

    /** The effective preference for a task type: the per-task override, else the global. */
    public double qualityPreferenceFor(String taskType) {
        Double byTask = taskType == null ? null : qualityPreferenceByTask.get(taskType);
        return byTask != null ? byTask : qualityPreference;
    }

    /** The effective weight of a component for a tenant (override → default → built-in). */
    public double weightFor(String tenant, String component) {
        TenantOverride override = tenant == null ? null : tenants.get(tenant);
        if (override != null && override.weights() != null && override.weights().containsKey(component)) {
            return override.weights().get(component);
        }
        return weights.getOrDefault(component, DEFAULT_WEIGHTS.getOrDefault(component, 1.0));
    }

    /** The effective cost weight for a tenant. */
    public double costWeightFor(String tenant) {
        TenantOverride override = tenant == null ? null : tenants.get(tenant);
        return override != null && override.costWeight() != null ? override.costWeight() : costWeight;
    }
}
