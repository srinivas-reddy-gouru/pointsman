package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.routing.bandit.ThompsonSampling.Beta;

import java.util.Map;

/**
 * An immutable snapshot of the policy service's published Thompson posteriors — the bandit twin
 * of the model-registry snapshot pattern: fetched whole by {@link BanditParametersRegistry}'s
 * background poll, held in an {@code AtomicReference}, read (never mutated) by the hot path.
 *
 * <p>Keys are the learner's own keying, {@code "{tenant}:{taskType}"}; arms are candidate ids
 * ({@code "provider:model"}). A key or arm absent from the snapshot samples from
 * {@link Beta#UNIFORM} — the Python sampler's own cold-start prior, not a separate defaults path.
 *
 * @param version     the learner's monotonic version at fetch time (gauged for dashboards)
 * @param keys        per-key, per-arm Beta posteriors
 * @param fetchedAtMs local wall-clock of the successful fetch — drives the staleness/age gauge
 * @param lintsKeys   R5: per-key, per-arm published LinTS state (θ̂ + chol(A⁻¹)) for
 *                    gateway-side Linear Thompson sampling; empty when the learner has none
 * @param seeded      R7: per-key, per-arm the share of α+β that came from an OFFLINE PRIOR
 *                    rather than from observed traffic. Deliberately NOT part of {@link Beta} -
 *                    the sampler must draw from the posterior whatever produced it, and nothing
 *                    on the sampling path may branch on this. It exists so a belief can be
 *                    DECOMPOSED on a surface: "10 observations of a bake-off and 4 of your
 *                    traffic" is an explanation, "α=8.2 β=6.8" is not. Empty for a learner that
 *                    publishes no seeding, which every learner did before R7.
 */
public record BanditParameters(long version, Map<String, Map<String, Beta>> keys, long fetchedAtMs,
                               Map<String, Map<String, LinTSSampling.Arm>> lintsKeys,
                               Map<String, Map<String, Double>> seeded) {

    /** Thompson-only shape (pre-R5 call sites and tests). */
    public BanditParameters(long version, Map<String, Map<String, Beta>> keys, long fetchedAtMs) {
        this(version, keys, fetchedAtMs, Map.of(), Map.of());
    }

    /** Pre-R7 shape - every call site that predates the offline-share disclosure. */
    public BanditParameters(long version, Map<String, Map<String, Beta>> keys, long fetchedAtMs,
                            Map<String, Map<String, LinTSSampling.Arm>> lintsKeys) {
        this(version, keys, fetchedAtMs, lintsKeys, Map.of());
    }

    /** The offline share of this arm's evidence, or 0 when nothing was ever seeded for it. */
    public double seededFor(String key, String armId) {
        return seeded.getOrDefault(key, Map.of()).getOrDefault(armId, 0.0);
    }

    /** The arm's published posterior, or the uniform cold-start prior when unpublished. */
    public Beta betaFor(String key, String armId) {
        return keys.getOrDefault(key, Map.of()).getOrDefault(armId, Beta.UNIFORM);
    }

    /** Whether the learner has published anything for this (tenant, taskType) key. */
    public boolean hasKey(String key) {
        return keys.containsKey(key);
    }

    /** The published LinTS arms for a key (R5), or empty when unpublished (cold start). */
    public Map<String, LinTSSampling.Arm> lintsFor(String key) {
        return lintsKeys.getOrDefault(key, Map.of());
    }
}
