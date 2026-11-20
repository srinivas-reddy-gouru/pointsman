package dev.pointsman.gateway.cache;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;
import java.util.function.DoubleSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Unit tests for {@link TemperatureCachePolicy} — the GPTCache skip-probability math, the
 * mode-resolution precedence (per-request override → live Environment → legacy-flag default), and the
 * per-temperature eligibility decisions.
 */
class TemperatureCachePolicyTest {

    private static CacheProperties props(boolean allowNondeterministicSemantic) {
        return new CacheProperties(
                true, "exact", "v1", 20, allowNondeterministicSemantic,
                new CacheProperties.L1(10_000, 15),
                new CacheProperties.L2(24, 0.85),
                Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, "hashing-text-v1", false)),
                Map.of());
    }

    private static TemperatureCachePolicy policy(MockEnvironment env, boolean legacyFlag) {
        return new TemperatureCachePolicy(env, props(legacyFlag));
    }

    private static TemperatureCachePolicy policy(MockEnvironment env, boolean legacyFlag, DoubleSupplier rng) {
        return new TemperatureCachePolicy(env, props(legacyFlag), rng);
    }

    // ── skip-probability math (GPTCache: P(skip) = 1 / (1 + e^(1/t))) ─────────────────

    @Test
    void skipProbabilityRisesWithTemperatureAndIsBoundedAtTheEnds() {
        assertThat(TemperatureCachePolicy.skipProbability(0.0)).isEqualTo(0.0);
        assertThat(TemperatureCachePolicy.skipProbability(-1.0)).isEqualTo(0.0);
        assertThat(TemperatureCachePolicy.skipProbability(0.5)).isCloseTo(0.1192, within(1e-4));
        assertThat(TemperatureCachePolicy.skipProbability(0.8)).isCloseTo(0.2227, within(1e-4));
        assertThat(TemperatureCachePolicy.skipProbability(1.0)).isCloseTo(0.2689, within(1e-4));
        assertThat(TemperatureCachePolicy.skipProbability(2.0)).isEqualTo(1.0);
        assertThat(TemperatureCachePolicy.skipProbability(5.0)).isEqualTo(1.0);
        // strictly increasing across the probabilistic band
        assertThat(TemperatureCachePolicy.skipProbability(0.8))
                .isGreaterThan(TemperatureCachePolicy.skipProbability(0.5));
    }

    // ── mode resolution precedence ───────────────────────────────────────────────────

    @Test
    void perRequestOverrideWinsOverEverything() {
        MockEnvironment env = new MockEnvironment().withProperty("pointsman.cache.temperature-mode", "probabilistic");
        assertThat(policy(env, true).effectiveMode(TemperatureMode.EXACT_ONLY))
                .isEqualTo(TemperatureMode.EXACT_ONLY);
    }

    @Test
    void liveEnvironmentValueUsedWhenNoOverride() {
        MockEnvironment env = new MockEnvironment().withProperty("pointsman.cache.temperature-mode", "full");
        assertThat(policy(env, false).effectiveMode(null)).isEqualTo(TemperatureMode.FULL);
    }

    @Test
    void defaultDerivesFromLegacyFlagWhenNothingConfigured() {
        assertThat(policy(new MockEnvironment(), false).effectiveMode(null)).isEqualTo(TemperatureMode.EXACT_ONLY);
        assertThat(policy(new MockEnvironment(), true).effectiveMode(null)).isEqualTo(TemperatureMode.FULL);
    }

    @Test
    void unknownEnvironmentValueFallsBackToDefault() {
        MockEnvironment env = new MockEnvironment().withProperty("pointsman.cache.temperature-mode", "nonsense");
        assertThat(policy(env, false).effectiveMode(null)).isEqualTo(TemperatureMode.EXACT_ONLY);
    }

    // ── semantic (L2) eligibility per temperature ────────────────────────────────────

    @Test
    void deterministicTemperaturesAreAlwaysSemanticEligible() {
        TemperatureCachePolicy p = policy(new MockEnvironment(), false);
        for (TemperatureMode mode : TemperatureMode.values()) {
            assertThat(p.semanticEligibleForTemperature(mode, 0.0)).isTrue();
        }
    }

    /** Ruling R4 (September 2026 review): an ABSENT temperature is not deterministic - the
     *  provider samples at its own default for it - so it follows the same policy as any
     *  temperature above zero. Until this slice this class pinned null as always eligible. */
    @Test
    void anAbsentTemperatureFollowsTheSampledPolicy_R4() {
        TemperatureCachePolicy p = policy(new MockEnvironment(), false);
        assertThat(p.semanticEligibleForTemperature(TemperatureMode.EXACT_ONLY, null)).isFalse();
        assertThat(p.semanticEligibleForTemperature(TemperatureMode.FULL, null)).isTrue();
        assertThat(p.semanticEligibleForTemperature(TemperatureMode.PROBABILISTIC, null)).isTrue();
        assertThat(p.coalesceEligibleForTemperature(TemperatureMode.EXACT_ONLY, null)).isFalse();
        assertThat(p.coalesceEligibleForTemperature(TemperatureMode.FULL, null)).isTrue();
    }

    @Test
    void highTemperatureSemanticEligibilityDependsOnMode() {
        TemperatureCachePolicy p = policy(new MockEnvironment(), false);
        assertThat(p.semanticEligibleForTemperature(TemperatureMode.EXACT_ONLY, 0.8)).isFalse();
        assertThat(p.semanticEligibleForTemperature(TemperatureMode.FULL, 0.8)).isTrue();
        assertThat(p.semanticEligibleForTemperature(TemperatureMode.PROBABILISTIC, 0.8)).isTrue();
    }

    // ── single-flight coalescing per temperature ─────────────────────────────────────

    @Test
    void highTemperatureCoalescingOnlyInFullMode() {
        TemperatureCachePolicy p = policy(new MockEnvironment(), false);
        assertThat(p.coalesceEligibleForTemperature(TemperatureMode.FULL, 0.8)).isTrue();
        assertThat(p.coalesceEligibleForTemperature(TemperatureMode.PROBABILISTIC, 0.8)).isFalse();
        assertThat(p.coalesceEligibleForTemperature(TemperatureMode.EXACT_ONLY, 0.8)).isFalse();
        // deterministic always coalesces
        assertThat(p.coalesceEligibleForTemperature(TemperatureMode.PROBABILISTIC, 0.0)).isTrue();
    }

    // ── probabilistic skip draw ──────────────────────────────────────────────────────

    @Test
    void shouldSkipReadOnlyInProbabilisticModeAndOnlyWhenDrawIsBelowProbability() {
        // P(skip) at 0.8 ≈ 0.2227. A draw of 0.10 is below → skip; 0.90 is above → don't.
        assertThat(policy(new MockEnvironment(), false, () -> 0.10)
                .shouldSkipRead(TemperatureMode.PROBABILISTIC, 0.8)).isTrue();
        assertThat(policy(new MockEnvironment(), false, () -> 0.90)
                .shouldSkipRead(TemperatureMode.PROBABILISTIC, 0.8)).isFalse();

        // never skips outside PROBABILISTIC, regardless of draw
        assertThat(policy(new MockEnvironment(), false, () -> 0.0)
                .shouldSkipRead(TemperatureMode.FULL, 0.8)).isFalse();
        assertThat(policy(new MockEnvironment(), false, () -> 0.0)
                .shouldSkipRead(TemperatureMode.EXACT_ONLY, 0.8)).isFalse();

        // deterministic temperatures never skip even in PROBABILISTIC (P = 0)
        assertThat(policy(new MockEnvironment(), false, () -> 0.0)
                .shouldSkipRead(TemperatureMode.PROBABILISTIC, 0.0)).isFalse();
        // R4: an ABSENT temperature samples at the provider's default (1.0, P(skip) ~ 0.27): a draw
        // of 0.10 skips, 0.90 does not. Until this slice null never skipped.
        assertThat(policy(new MockEnvironment(), false, () -> 0.10)
                .shouldSkipRead(TemperatureMode.PROBABILISTIC, null)).isTrue();
        assertThat(policy(new MockEnvironment(), false, () -> 0.90)
                .shouldSkipRead(TemperatureMode.PROBABILISTIC, null)).isFalse();
    }
}
