package dev.pointsman.gateway.routing.bandit;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/**
 * The R3 per-tenant reward configuration surface (docs/bandit-routing-research.md §R3): component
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
        Map<String, TenantOverride> tenants
) {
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

    private static final Map<String, Double> DEFAULT_WEIGHTS = Map.of(
            LATENCY, 1.0, LENGTH, 0.5, FORMAT, 1.0, EXPLICIT, 3.0, JUDGE, 1.0,
            REGENERATION, 2.0, ACCEPTANCE, 1.5, ABANDONMENT, 0.5);

    public RewardProperties {
        latencyTargetMs = latencyTargetMs == null ? 2000L : latencyTargetMs;
        costWeight = costWeight == null ? 1.0 : costWeight;
        weights = weights == null ? DEFAULT_WEIGHTS : weights;
        judge = judge == null ? new Judge(null, null) : judge;
        tenants = tenants == null ? Map.of() : tenants;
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
