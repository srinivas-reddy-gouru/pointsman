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
         *  {@code qualityPreference}. ONE DELIMITED STRING - "knowledge=0.9,code=0.7" -
         *  deliberately not a Map component: Spring's relaxed binding cannot address a
         *  camelCase map key from an environment variable, so a Map here bound from yaml and
         *  SILENTLY IGNORED the env spelling this stack actually uses - the fifth
         *  documented-but-never-routed configuration this program has found, and the first
         *  at the binding layer rather than compose (proven 2026-09-01: an out-of-range
         *  BY_TASK value booted cleanly). A string binds identically from every source, and
         *  the parse refuses bad entries by name at boot. */
        String qualityPreferenceByTask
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
     * Under {@link RewardComposition#ADDITIVE} this is the quality-preference partition: the
     * answer side takes p, this side takes the complement. Under {@link RewardComposition#RATE}
     * it is the same partition: these leave the quality numerator, everything else composes it.
     *
     * <p>THE RULING THAT DECIDES MEMBERSHIP (2026-09-01, the length-is-not-quality slice): the
     * answer side is what a RATER would have an opinion about; the consumption side is what the
     * request cost to produce, INCLUDING WHETHER IT ARRIVED WHOLE. {@code length} is a shape
     * check, near constant at 1.0 on healthy traffic - before this ruling it occupied the
     * answer side alone on every unrated request, so a high preference multiplied a constant
     * and top-arm separation compressed 5x with nothing telling the operator (measured on the
     * 2026-09-01 corpus recomposition: top-pair gap 0.021 at p=0 against 0.004 at p=0.9).
     * Moving it here makes unrated traffic compose as pure efficiency at every preference -
     * the empty-answer-side rule finally fires as designed - and it moves for BOTH shapes,
     * because two definitions of quality inside one gateway is the drift shape this program
     * exists to close.
     *
     * <p>Stated consequence for RATE: length leaves its numerator and RATE's denominator formula
     * is unchanged (a truncation is not a resource), so under RATE a truncated response is
     * scored by its true quality components alone. The additive shape keeps the truncation
     * penalty in the efficiency mean, where its small weight still bites.
     *
     * <p>The partition stays TOTAL over the closed vocabulary above: {@code error_penalty}
     * never reaches a composition (floor override, returns first); {@code format},
     * {@code explicit}, {@code judge} and the three reserved Layer-2 behaviour signals are
     * rater-opinion components and compose the answer side.
     */
    public static final java.util.Set<String> CONSUMPTION_COMPONENTS =
            java.util.Set.of(LATENCY, COST, LENGTH);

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
        qualityPreferenceByTask = qualityPreferenceByTask == null ? "" : qualityPreferenceByTask.trim();
        parseByTask(qualityPreferenceByTask);   // validates at boot; bad entries refuse by name
    }

    /** "knowledge=0.9,code=0.7" -> map; blank -> empty. Refuses malformed pairs and
     *  out-of-range values naming the offending entry. */
    private static Map<String, Double> parseByTask(String spec) {
        if (spec == null || spec.isBlank()) {
            return Map.of();
        }
        Map<String, Double> out = new java.util.LinkedHashMap<>();
        for (String pair : spec.split(",")) {
            String[] kv = pair.trim().split("=", 2);
            if (kv.length != 2 || kv[0].isBlank()) {
                throw new IllegalArgumentException(
                        "pointsman.bandit.reward.quality-preference-by-task: malformed entry '"
                        + pair.trim() + "' - expected task=value pairs like knowledge=0.9");
            }
            double v;
            try {
                v = Double.parseDouble(kv[1].trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(
                        "pointsman.bandit.reward.quality-preference-by-task." + kv[0].trim()
                        + " is not a number: '" + kv[1].trim() + "'");
            }
            requireUnit("pointsman.bandit.reward.quality-preference-by-task." + kv[0].trim(), v);
            out.put(kv[0].trim(), v);
        }
        return Map.copyOf(out);
    }

    /** Out-of-range preference refuses at boot, naming the key - never clamped, never ignored. */
    private static void requireUnit(String key, Double v) {
        if (v == null || v.isNaN() || v < 0.0 || v > 1.0) {
            throw new IllegalArgumentException(key + " must be between 0.0 and 1.0, got " + v);
        }
    }

    /** The effective preference for a task type: the per-task override, else the global. */
    public double qualityPreferenceFor(String taskType) {
        Double byTask = taskType == null ? null : parseByTask(qualityPreferenceByTask).get(taskType);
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
