package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.routing.bandit.RewardComputer.RewardBreakdown;
import dev.pointsman.gateway.routing.bandit.RewardComputer.RewardSignals;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * R3 acceptance 1–5 (docs/project/research/bandit-routing-research.md §R3): components compute independently in
 * range; composition normalizes over PRESENT components only (missing ≠ zero); the hard-failure
 * floor dominates; per-tenant weights change the reward; cost normalizes against the candidate
 * price range, never raw dollars.
 */
class RewardComputerTest {

    private static RewardProperties props(Map<String, RewardProperties.TenantOverride> tenants) {
        return new RewardProperties(2000L, 1.0, null, null, tenants);
    }

    private final RewardComputer computer = new RewardComputer(props(Map.of()));

    private static RewardSignals signals(long latencyMs, String finishReason,
                                         Integer prompt, Integer completion,
                                         double cost, List<Double> candidateCosts,
                                         Double explicit) {
        return new RewardSignals(false, latencyMs, finishReason, prompt, completion,
                cost, candidateCosts, explicit, null);
    }

    // ── acceptance 1: components independent, in documented range ────────────

    @Test
    void latencyScoreIsOneAtTargetAndDecaysToZeroAtTwiceTarget() {
        assertThat(component(signals(1000, "stop", 10, 20, 0, null, null), "latency")).isEqualTo(1.0);
        assertThat(component(signals(2000, "stop", 10, 20, 0, null, null), "latency")).isEqualTo(1.0);
        assertThat(component(signals(3000, "stop", 10, 20, 0, null, null), "latency")).isEqualTo(0.5);
        assertThat(component(signals(4000, "stop", 10, 20, 0, null, null), "latency")).isEqualTo(0.0);
        assertThat(component(signals(9999, "stop", 10, 20, 0, null, null), "latency")).isEqualTo(0.0);
    }

    @Test
    void lengthSanityCatchesDegenerateOutputs() {
        assertThat(component(signals(100, "stop", 10, 0, 0, null, null), "length")).isEqualTo(0.0);   // empty
        assertThat(component(signals(100, "length", 10, 20, 0, null, null), "length")).isEqualTo(0.3); // truncated
        assertThat(component(signals(100, "stop", 2, 500, 0, null, null), "length")).isEqualTo(0.5);   // absurd
        assertThat(component(signals(100, "stop", 10, 200, 0, null, null), "length")).isEqualTo(1.0);  // sane
    }

    @Test
    void everyComponentAndTheComposedRewardStayInUnitRange() {
        RewardBreakdown b = computer.compute(
                signals(50_000, "length", 1, 999, 0.01, List.of(0.001, 0.02), 0.0), "t");
        assertThat(b.reward()).isBetween(0.0, 1.0);
        b.components().values().forEach(v -> assertThat(v).isBetween(0.0, 1.0));
    }

    // ── acceptance 2: present-only normalization, missing ≠ zero ─────────────

    @Test
    void compositionNormalizesOverPresentComponentsOnly() {
        // Layer-1-only (no cost alternatives, no feedback): a VALID reward from what's present.
        RewardBreakdown layer1 = computer.compute(signals(2000, "stop", 10, 20, 0.001, null, null), "t");
        assertThat(layer1.components()).containsOnlyKeys("latency", "length");
        assertThat(layer1.reward()).isEqualTo(1.0);   // both present components are 1.0

        // Missing ≠ zero: adding a PERFECT explicit signal must NOT decrease the reward, and a
        // BAD explicit signal must pull it down — the component genuinely joins the composition.
        RewardBreakdown withGoodExplicit = computer.compute(
                signals(2000, "stop", 10, 20, 0.001, null, 1.0), "t");
        assertThat(withGoodExplicit.reward()).isEqualTo(1.0);
        RewardBreakdown withBadExplicit = computer.compute(
                signals(2000, "stop", 10, 20, 0.001, null, 0.0), "t");
        // explicit weight 3 vs latency 1 + length 0.5 → (1·1 + 0.5·1 + 3·0) / 4.5 = 1.5/4.5
        assertThat(withBadExplicit.reward()).isCloseTo(1.5 / 4.5, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(withBadExplicit.components()).containsKey("explicit");
    }

    // ── acceptance 3: the hard-failure floor dominates ────────────────────────

    @Test
    void aFastFailureScoresTheFloorDespitePerfectLatency() {
        RewardBreakdown failed = computer.compute(RewardSignals.failure(), "t");
        assertThat(failed.reward()).isEqualTo(0.0);
        assertThat(failed.components()).containsEntry("error_penalty", 0.0)
                .doesNotContainKey("latency");   // an override, not a weighted term
    }

    // ── acceptance 4: per-tenant weights change the reward ────────────────────

    @Test
    void tenantWeightsChangeTheRewardForTheSameSignals() {
        RewardComputer perTenant = new RewardComputer(props(Map.of(
                "cost-hawk", new RewardProperties.TenantOverride(10.0, null),
                "quality-first", new RewardProperties.TenantOverride(0.1, null))));
        // Expensive-relative-to-alternatives request, otherwise perfect.
        RewardSignals s = signals(1000, "stop", 10, 20, 0.02, List.of(0.001, 0.02), null);

        double costHawk = perTenant.compute(s, "cost-hawk").reward();
        double qualityFirst = perTenant.compute(s, "quality-first").reward();

        assertThat(costHawk).isLessThan(qualityFirst);   // same signals, different tradeoff
    }

    // ── acceptance 5: cost is relative to the candidate range, not raw dollars ──

    @Test
    void theSameDollarCostPenalizesMoreWhenAlternativesAreCheaper() {
        double cost = 0.010;
        // Alternatives at a tenth of the price → chosen arm is the expensive end → cost ≈ 0.
        double cheapAlternatives = component(
                signals(2000, "stop", 10, 20, cost, List.of(0.001, cost), null), "cost");
        // Alternatives at the same price ± noise → chosen arm mid-range → penalized less.
        double similarAlternatives = component(
                signals(2000, "stop", 10, 20, cost, List.of(0.009, 0.011), null), "cost");

        assertThat(cheapAlternatives).isEqualTo(0.0);
        assertThat(similarAlternatives).isGreaterThan(0.4);

        // Degenerate range / single candidate → the component is ABSENT, never imputed.
        RewardBreakdown noRange = computer.compute(
                signals(2000, "stop", 10, 20, cost, List.of(cost, cost), null), "t");
        assertThat(noRange.components()).doesNotContainKey("cost");
    }

    private double component(RewardSignals s, String name) {
        RewardBreakdown b = computer.compute(s, "t");
        assertThat(b.components()).containsKey(name);
        return b.components().get(name);
    }
}
