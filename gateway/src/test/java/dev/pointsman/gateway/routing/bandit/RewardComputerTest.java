package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.routing.bandit.RewardComputer.RewardBreakdown;
import dev.pointsman.gateway.routing.bandit.RewardComputer.RewardSignals;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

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
        // Since length-is-not-quality, the sides compose as: answer = explicit alone at 0.0,
        // consumption = (1*latency + 0.5*length)/1.5 = 1.0 - so 0.3 * 0 + 0.7 * 1.0. The
        // PROPERTY is unchanged: a bad explicit signal genuinely pulls the reward down from
        // 1.0, never imputed away, and now it is the ONLY thing on the answer side.
        assertThat(withBadExplicit.reward()).isCloseTo(0.7,
                org.assertj.core.data.Offset.offset(1e-9));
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

    // -- the quality preference: one knob, per task type (the 2026-09-01 ruling) ----------

    private static RewardComputer atPreference(double global, Map<String, Double> byTask) {
        return new RewardComputer(new RewardProperties(2000L, 1.0, null, null, Map.of(),
                global, byTask));
    }

    /** Accurate, slow, expensive: perfect quality signal, latency past target, priciest arm. */
    private static RewardSignals accurateSlowExpensive() {
        return signals(4000, "stop", 10, 20, 1.10, List.of(0.10, 1.10), 1.0);
    }

    /** Sloppier, fast, cheap: the arm efficiency loves. */
    private static RewardSignals sloppyFastCheap() {
        return signals(200, "stop", 10, 20, 0.10, List.of(0.10, 1.10), 0.55);
    }

    /**
     * THE PIN THIS SLICE EXISTS FOR, red first: at a high quality preference the accurate
     * slow expensive arm must OUTRANK the cheap fast sloppy one. Against the pre-knob
     * composition this fails - the internal weights let two perfect efficiency scores
     * outvote a 0.45 quality gap - which is exactly the behaviour the last run measured
     * on the knowledge key and exactly what the knob exists to change.
     */
    @Test
    void atHighPreferenceTheAccurateArmOutranksTheCheapOne() {
        RewardComputer c = atPreference(0.8, Map.of());
        double accurate = c.compute(accurateSlowExpensive(), null, null).reward();
        double cheap = c.compute(sloppyFastCheap(), null, null).reward();
        assertThat(accurate).isGreaterThan(cheap);
    }

    /** The default stays cost-leaning: the same pair ranks the other way at 0.3. */
    @Test
    void theSameRankingInvertsAtTheCostLeaningDefault() {
        RewardComputer c = atPreference(0.3, Map.of());
        assertThat(c.compute(sloppyFastCheap(), null, null).reward())
                .isGreaterThan(c.compute(accurateSlowExpensive(), null, null).reward());
    }

    /**
     * Monotonicity is the criticism this knob answers - a dial that reverses direction
     * somewhere in its range is worse than the four weights it replaced. As preference
     * rises: the accurate arm never falls, the cheap arm never rises, and the ranking
     * crosses at most once.
     */
    @Test
    void theKnobIsMonotoneAcrossItsRange() {
        double prevA = -1, prevB = 2;
        int crossings = 0;
        Boolean prevAWins = null;
        for (int i = 0; i <= 20; i++) {
            double pref = i / 20.0;
            RewardComputer c = atPreference(pref, Map.of());
            double a = c.compute(accurateSlowExpensive(), null, null).reward();
            double b = c.compute(sloppyFastCheap(), null, null).reward();
            assertThat(a).as("accurate arm at p=%s must not fall", pref)
                    .isGreaterThanOrEqualTo(prevA - 1e-9);
            assertThat(b).as("cheap arm at p=%s must not rise", pref)
                    .isLessThanOrEqualTo(prevB + 1e-9);
            boolean aWins = a > b;
            if (prevAWins != null && aWins != prevAWins) crossings++;
            prevAWins = aWins; prevA = a; prevB = b;
        }
        assertThat(crossings).as("one dial, one crossover").isLessThanOrEqualTo(1);
    }

    /** knowledge: 0.9 beats the 0.2 global for knowledge traffic and ONLY knowledge traffic. */
    @Test
    void aPerTaskOverrideAppliesToItsTaskAlone() {
        RewardComputer c = atPreference(0.2, Map.of("knowledge", 0.9));
        double accK = c.compute(accurateSlowExpensive(), null, "knowledge").reward();
        double cheapK = c.compute(sloppyFastCheap(), null, "knowledge").reward();
        double accChat = c.compute(accurateSlowExpensive(), null, "chat").reward();
        double cheapChat = c.compute(sloppyFastCheap(), null, "chat").reward();
        assertThat(accK).isGreaterThan(cheapK);
        assertThat(cheapChat).isGreaterThan(accChat);
    }

    /**
     * No quality signal, no effect: the preference reweights sides, it never invents one.
     * Unrated traffic must compose identically at EVERY preference, or a high-preference
     * task with no feedback drifts toward uniform routing with nothing saying so - the
     * compression this pin exists to forbid.
     *
     * <p>STRENGTHENED after passing coincidentally: the first fixture had length 1.0 AND a
     * consumption mean of 1.0, so p*1 + (1-p)*1 hid the preference at every value - the pin
     * proved the property at the one point where it cannot fail. The third fixture this
     * program has found agreeing with a bug rather than testing it (the budget oracle's
     * seeded the wrong id; the stream replayer's carried usage it never checked): a fixture
     * whose values coincide can prove a property only where the property cannot fail. This
     * one now has a consumption mean far from 1.0 (slow AND priciest: latency 0.0, cost 0.0)
     * while length reads 1.0, and sweeps the whole dial the way the monotonicity pin does.
     */
    @Test
    void thePreferenceIsInertWithoutAQualitySignal() {
        RewardSignals unratedSlowExpensive = signals(4000, "stop", 10, 20, 1.10, List.of(0.10, 1.10), null);
        double reference = atPreference(0.0, Map.of()).compute(unratedSlowExpensive, null, null).reward();
        assertThat(reference).as("a sanity anchor: this fixture is far from 1.0").isLessThan(0.5);
        for (int i = 0; i <= 20; i++) {
            double pref = i / 20.0;
            assertThat(atPreference(pref, Map.of()).compute(unratedSlowExpensive, null, null).reward())
                    .as("unrated traffic must be preference-blind at p=%s", pref)
                    .isEqualTo(reference);
        }
    }

    /** The late feedback observation's weight derives from the preference as p/(1-p) - and at
     *  p=0.75 that is exactly 3.0, the constant it replaces, so the pre-knob arithmetic is a
     *  point on the new dial rather than a discarded behaviour. */
    @Test
    void theLateFeedbackWeightDerivesFromThePreference() {
        assertThat(atPreference(0.75, Map.of()).lateExplicitWeight(null)).isEqualTo(3.0);
        assertThat(atPreference(0.3, Map.of()).lateExplicitWeight(null)).isCloseTo(0.4286, within(1e-3));
        assertThat(atPreference(0.2, Map.of("knowledge", 0.75)).lateExplicitWeight("knowledge"))
                .isEqualTo(3.0);
        assertThat(atPreference(1.0, Map.of()).lateExplicitWeight(null)).isEqualTo(99.0);
    }

    /** The hard-failure floor is not a weighted term and no preference moves it. */
    @Test
    void theFloorIsUntouchedByThePreference() {
        assertThat(atPreference(0.9, Map.of())
                .compute(RewardSignals.failure(), null, "knowledge").reward()).isEqualTo(0.0);
    }
}
