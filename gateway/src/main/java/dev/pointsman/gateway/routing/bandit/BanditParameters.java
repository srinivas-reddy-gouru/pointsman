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
 * @param originalSeedStrength R7, renamed by R8 (September 2026 review, F11): per-key, per-arm
 *                    the strength the operator seeded the arm with ORIGINALLY, in
 *                    pseudo-observations. It is provenance, not a share of the current belief:
 *                    the learner's R4 discount and cap shrink α+β while this number stays what
 *                    it was on the day of the seed. Deliberately NOT part of {@link Beta} - the
 *                    sampler must draw from the posterior whatever produced it, and nothing on
 *                    the sampling path may branch on this. It exists so a surface can say what
 *                    an arm was seeded with. Empty for a learner that publishes no seeding.
 */
public record BanditParameters(long version, Map<String, Map<String, Beta>> keys, long fetchedAtMs,
                               Map<String, Map<String, LinTSSampling.Arm>> lintsKeys,
                               Map<String, Map<String, Double>> originalSeedStrength,
                               Map<String, Map<String, Coverage>> coverage) {

    /**
     * ts2 (accountable-learning contract, 17 Oct 2026): how much of an arm's belief came from what - published APART
     * from the posterior and, like the seed strength, never read on the sampling path. {@code observed} is the number
     * of terminal observations applied (one per decision attempt on this arm); {@code rated} is how many of them carry
     * a rating now; the effective discounted mass is {@code alpha + beta - 2}. Three different quantities: a sparse,
     * voluntary rating sample is a biased one, and a surface that blends them over-reads it.
     */
    public record Coverage(long observed, long rated) { }

    /** Pre-ts2 shape: no coverage published. */
    public BanditParameters(long version, Map<String, Map<String, Beta>> keys, long fetchedAtMs,
                            Map<String, Map<String, LinTSSampling.Arm>> lintsKeys,
                            Map<String, Map<String, Double>> originalSeedStrength) {
        this(version, keys, fetchedAtMs, lintsKeys, originalSeedStrength, Map.of());
    }

    /** The arm's published ts2 coverage, or null for a ts1 key or a learner that publishes none. */
    public Coverage coverageFor(String key, String armId) {
        return coverage.getOrDefault(key, Map.of()).get(armId);
    }

    /** Thompson-only shape (pre-R5 call sites and tests). */
    public BanditParameters(long version, Map<String, Map<String, Beta>> keys, long fetchedAtMs) {
        this(version, keys, fetchedAtMs, Map.of(), Map.of());
    }

    /** Pre-R7 shape - every call site that predates the offline-share disclosure. */
    public BanditParameters(long version, Map<String, Map<String, Beta>> keys, long fetchedAtMs,
                            Map<String, Map<String, LinTSSampling.Arm>> lintsKeys) {
        this(version, keys, fetchedAtMs, lintsKeys, Map.of());
    }

    /** The strength this arm was originally seeded with, or 0 when it never was. */
    public double originalSeedStrengthFor(String key, String armId) {
        return originalSeedStrength.getOrDefault(key, Map.of()).getOrDefault(armId, 0.0);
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
