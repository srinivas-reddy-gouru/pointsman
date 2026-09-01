package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.routing.bandit.RewardComputer.RewardBreakdown;
import dev.pointsman.gateway.routing.bandit.RewardComputer.RewardSignals;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The reward-composition ruling, pinned. {@link RewardComposition#ADDITIVE} is the default and
 * every assertion about it here describes what SHIPS; {@link RewardComposition#RATE} is opt-in and
 * every assertion about it describes what the flag buys.
 *
 * <h2>Why this class exists at all</h2>
 * A 3000-request run over four real models ranked the two most accurate arms LAST
 * (gpt-4o-mini 0.938, deepseek 0.931, claude 0.559, grok 0.388, against bake-off accuracies of
 * 86.9 / 88.0 / 92.9 / 94.9). The mechanism was not a bug in any component: it was the SHAPE.
 * Latency, relative cost and length sanity are three efficiency terms voting in one weighted mean
 * against one quality term, so a wrong answer that arrived quickly and cheaply still scored
 * respectably. {@link #M_QUALITY_NOT_OUTVOTED_fastCheapWrongAnswerScoresNearZeroOnlyUnderRate}
 * is that finding as an assertion, and it is red against the shipped shape by construction - the
 * same signals, the same weights, two numbers a factor of five apart.
 */
class RewardCompositionTest {

    private static final Offset<Double> EPS = Offset.offset(1e-9);

    /** Default weights: latency 1.0, length 0.5, explicit 3.0, cost-weight 1.0, target 2000ms. */
    private static RewardProperties props() {
        return new RewardProperties(2000L, 1.0, null, null, Map.of());
    }

    private final RewardComputer additive = new RewardComputer(props(), RewardComposition.ADDITIVE);
    private final RewardComputer rate = new RewardComputer(props(), RewardComposition.RATE);

    /** A DeepSeek-shaped answer: 1173ms against a 2000ms budget, cheapest arm on the table. */
    private static RewardSignals fastAndCheap(Double explicitScore) {
        return new RewardSignals(false, 1173, "stop", 400, 200,
                0.001, List.of(0.001, 0.030), explicitScore, null);
    }

    // ── the non-negotiable one ───────────────────────────────────────────────

    /**
     * M-QUALITY-NOT-OUTVOTED. A fast, cheap, WRONG answer. Under the shipped additive shape it
     * scores 1.5/4.5 = 0.333 - a third of the way up, for an answer that was simply wrong - because
     * perfect latency (1.0), perfect relative cost (1.0) and sane length (1.0) outnumber the one
     * component that knew. Under the rate shape quality is the entire numerator, so the same
     * signals score under 0.1: the speed and the price only ever shorten or lengthen the cycle
     * the quality is divided by, and they cannot vote it up.
     */
    @Test
    void M_QUALITY_NOT_OUTVOTED_fastCheapWrongAnswerScoresNearZeroOnlyUnderRate() {
        RewardSignals wrong = fastAndCheap(0.0);

        double shipped = additive.compute(wrong, "t").reward();
        double ruled = rate.compute(wrong, "t").reward();

        // The measured defect, pinned so it cannot be quietly reintroduced as a "fix".
        assertThat(shipped).isGreaterThan(0.3);
        // The property this slice bought.
        assertThat(ruled).isLessThan(0.1);
        assertThat(shipped / ruled).isGreaterThan(3.0);
    }

    /**
     * M-RATE-QUALITY-GATE. The limiting case of the same property: with EVERY quality component at
     * zero the rate is exactly zero, however perfect the efficiency. No weight, no tenant override
     * and no candidate set can lift it, because the numerator is a product of nothing.
     */
    @Test
    void M_RATE_QUALITY_GATE_zeroQualityIsZeroRewardWhateverTheSpeedAndPrice() {
        // Empty completion (length 0.0) + a zero explicit rating: nothing good was observed.
        RewardSignals worthless = new RewardSignals(false, 1, "stop", 400, 0,
                0.001, List.of(0.001, 0.030), 0.0, null);

        assertThat(rate.compute(worthless, "t").reward()).isEqualTo(0.0);
        // The shipped shape scores it on speed and price alone.
        assertThat(additive.compute(worthless, "t").reward()).isGreaterThan(0.3);
    }

    /**
     * M-RATE-BOTH-DIALS. The argument for the shape, stated as a test.
     *
     * <p>The additive form CAN be made to score a wrong answer near zero - raise the quality weight
     * far enough and the efficiency terms are drowned out. But the same weight drowns them out for
     * CORRECT answers too, so a cheap fast right answer and an expensive slow right answer converge
     * on the same reward and the cost/latency trade is gone. It buys discrimination by surrendering
     * the trade; you cannot have both.
     *
     * <p>The rate form has both at once, because a gate in the numerator and a scale in the
     * denominator do not cancel: the wrong answer is near zero AND the two right answers stay far
     * apart.
     */
    @Test
    void M_RATE_BOTH_DIALS_discriminationAndCostSensitivityCoexistOnlyUnderRate() {
        // Since the quality-preference ruling (2026-09-01), additive's quality dial IS the
        // preference - internal weights no longer leak across the side partition - so the
        // additive half of this pin drives the knob to its quality-heavy end. The RATE half
        // keeps the raw quality-heavy weights it always used: preference governs ADDITIVE
        // (the shipped default) and RATE keeps its own two dials, which is this pin's point.
        RewardProperties qualityHeavy = new RewardProperties(2000L, 1.0,
                Map.of(RewardProperties.LATENCY, 1.0, RewardProperties.LENGTH, 0.5,
                        RewardProperties.EXPLICIT, 200.0), null, Map.of());
        RewardProperties preferenceHeavy = new RewardProperties(2000L, 1.0,
                Map.of(RewardProperties.LATENCY, 1.0, RewardProperties.LENGTH, 0.5,
                        RewardProperties.EXPLICIT, 200.0), null, Map.of(), 0.99, null);
        RewardComputer additiveHeavy = new RewardComputer(preferenceHeavy, RewardComposition.ADDITIVE);
        RewardComputer rateHeavy = new RewardComputer(qualityHeavy, RewardComposition.RATE);

        RewardSignals wrong = fastAndCheap(0.0);
        RewardSignals cheapRight = fastAndCheap(1.0);
        // Same right answer, from the slow expensive end of the same candidate set.
        RewardSignals dearRight = new RewardSignals(false, 4207, "stop", 400, 200,
                0.030, List.of(0.001, 0.030), 1.0, null);

        // Cranking the quality weight DOES suppress the wrong answer under both shapes...
        assertThat(additiveHeavy.compute(wrong, "t").reward()).isLessThan(0.05);
        assertThat(rateHeavy.compute(wrong, "t").reward()).isLessThan(0.05);

        // ...but under the additive shape it has flattened the trade: cheap-and-fast and
        // dear-and-slow are now the same reward to within a rounding error.
        double additiveSpread = additiveHeavy.compute(cheapRight, "t").reward()
                - additiveHeavy.compute(dearRight, "t").reward();
        assertThat(additiveSpread).isLessThan(0.02);

        // Under the rate shape the trade survives the same weight untouched.
        double rateSpread = rateHeavy.compute(cheapRight, "t").reward()
                - rateHeavy.compute(dearRight, "t").reward();
        assertThat(rateSpread).isGreaterThan(0.25);
    }

    // ── what an unobserved component does ────────────────────────────────────

    /**
     * M-RATE-ABSENT-CONSUMPTION-NOT-CHARGED. The present-only rule, carried over as a PROPERTY
     * rather than as arithmetic. An unobserved consumption does not lengthen the cycle, so an
     * absent cost component scores EXACTLY as the cheapest arm on the table does - a missing signal
     * never penalises, which is the invariant, and it is never imputed as an expensive arm either.
     */
    @Test
    void M_RATE_ABSENT_CONSUMPTION_NOT_CHARGED_missingCostIsNotACostlyArm() {
        RewardSignals cheapest = new RewardSignals(false, 1000, "stop", 400, 200,
                0.001, List.of(0.001, 0.030), 1.0, null);
        // One candidate: the cost component is ABSENT (Ruling 2's first omission).
        RewardSignals noAlternatives = new RewardSignals(false, 1000, "stop", 400, 200,
                0.001, List.of(0.001), 1.0, null);
        // A cache-WRITING request: cost omitted for Ruling 2's stated reason, untouched by this slice.
        RewardSignals cacheWrite = new RewardSignals(false, 1000, "stop", 400, 200,
                0.001, List.of(0.001, 0.030), 1.0, null, true);

        assertThat(rate.compute(noAlternatives, "t").components()).doesNotContainKey("cost");
        assertThat(rate.compute(cacheWrite, "t").components()).doesNotContainKey("cost");

        double withCheapestCost = rate.compute(cheapest, "t").reward();
        assertThat(rate.compute(noAlternatives, "t").reward()).isCloseTo(withCheapestCost, EPS);
        assertThat(rate.compute(cacheWrite, "t").reward()).isCloseTo(withCheapestCost, EPS);

        // And the priciest arm on the same table IS charged - the term is real when observed.
        RewardSignals dearest = new RewardSignals(false, 1000, "stop", 400, 200,
                0.030, List.of(0.001, 0.030), 1.0, null);
        assertThat(rate.compute(dearest, "t").reward()).isLessThan(withCheapestCost);
    }

    /**
     * M-RATE-NO-QUALITY-ABSENT. No usage, no rating, no judge: nothing about the ANSWER was
     * observed, so there is no rate to report. The reward is ABSENT - not zero (which would punish
     * an arm for a missing signal) and not neutral (which would invent an observation). The
     * additive shape still produces a number from latency alone, which is exactly the difference.
     */
    @Test
    void M_RATE_NO_QUALITY_ABSENT_aRateWithNoNumeratorIsNotANumber() {
        // completionTokens null (no usage from the provider) => no length component either.
        RewardSignals nothingAboutTheAnswer = new RewardSignals(false, 1000, null, null, null,
                0.0, null, null, null);

        RewardBreakdown ruled = rate.compute(nothingAboutTheAnswer, "t");
        assertThat(ruled.present()).isFalse();
        assertThat(ruled.components()).containsOnlyKeys("latency");

        RewardBreakdown shipped = additive.compute(nothingAboutTheAnswer, "t");
        assertThat(shipped.present()).isTrue();
        assertThat(shipped.reward()).isEqualTo(1.0);   // scored on speed alone
    }

    // ── what must not change ─────────────────────────────────────────────────

    /**
     * M-FLOOR-SURVIVES-BOTH-SHAPES. The hard-failure floor is an OVERRIDE that returns before any
     * composition runs, so it dominates under both shapes by construction rather than by
     * arithmetic. This slice does not touch it and this pin says so.
     */
    @Test
    void M_FLOOR_SURVIVES_BOTH_SHAPES_aFailedAttemptIsExactlyZeroUnderEitherComposition() {
        for (RewardComputer computer : List.of(additive, rate)) {
            RewardBreakdown failed = computer.compute(RewardSignals.failure(), "t");
            assertThat(failed.reward()).isEqualTo(0.0);
            assertThat(failed.present()).isTrue();
            assertThat(failed.components()).containsEntry("error_penalty", 0.0)
                    .doesNotContainKey("latency");
        }
    }

    /**
     * M-COMPONENTS-IDENTICAL-ACROSS-SHAPES. The composition changes how components combine, never
     * what they measure. The breakdown written to {@code decision_log.reward_components} is
     * byte-identical under both shapes, so the ops view and any offline analysis stay comparable
     * across the flip - which is what makes the two-run comparison possible at all.
     */
    @Test
    void M_COMPONENTS_IDENTICAL_ACROSS_SHAPES_onlyTheScalarDiffers() {
        RewardSignals s = fastAndCheap(0.4);
        assertThat(rate.compute(s, "t").components())
                .isEqualTo(additive.compute(s, "t").components());
        assertThat(rate.compute(s, "t").reward())
                .isNotCloseTo(additive.compute(s, "t").reward(), Offset.offset(1e-3));
    }

    /**
     * M-RATE-IN-UNIT-RANGE. The denominator is 1 plus non-negative consumptions and the numerator
     * is a weighted mean of [0,1] components, so the rate is in [0,1] STRUCTURALLY - the clamp is
     * belt-and-braces, not the thing doing the work. Pinned by asserting the raw ratio never needed
     * clamping across an extreme sweep.
     */
    @Test
    void M_RATE_IN_UNIT_RANGE_withoutTheClampDoingTheWork() {
        for (long latency : List.of(0L, 1L, 2000L, 60_000L, 600_000L)) {
            for (double cost : List.of(0.0, 0.001, 0.03, 100.0)) {
                for (Double explicit : new Double[]{null, 0.0, 0.5, 1.0}) {
                    RewardBreakdown b = rate.compute(new RewardSignals(false, latency, "stop",
                            400, 200, cost, List.of(0.0, 100.0), explicit, null), "t");
                    assertThat(b.reward()).isBetween(0.0, 1.0);
                }
            }
        }
    }

    /**
     * M-WTP-DIAL. Under the rate shape the per-tenant cost weight is RouterBench's
     * willingness-to-pay knob rather than a term weight: it says how many extra service cycles the
     * priciest arm on the table costs. The dial still points the same way - a cost-hawk tenant
     * scores the expensive arm lower - so the existing per-tenant surface keeps working, and at
     * 1.0 the priciest arm costs exactly one extra cycle.
     */
    @Test
    void M_WTP_DIAL_theCostWeightIsAnExchangeRateAndStillPointsTheSameWay() {
        RewardProperties perTenant = new RewardProperties(2000L, 1.0, null, null, Map.of(
                "cost-hawk", new RewardProperties.TenantOverride(10.0, null),
                "quality-first", new RewardProperties.TenantOverride(0.1, null)));
        RewardComputer computer = new RewardComputer(perTenant, RewardComposition.RATE);

        RewardSignals dearRight = new RewardSignals(false, 2000, "stop", 400, 200,
                0.030, List.of(0.001, 0.030), 1.0, null);

        assertThat(computer.compute(dearRight, "cost-hawk").reward())
                .isLessThan(computer.compute(dearRight, "quality-first").reward());

        // At cost-weight 1.0 the priciest arm costs exactly one extra cycle: quality 1 over
        // (1 + 2000/2000 + 1*1) = 3.
        assertThat(computer.compute(dearRight, "t").reward()).isCloseTo(1.0 / 3.0, EPS);
    }

    /**
     * M-RATE-USES-RAW-LATENCY-RATIO. The cycle charges {@code latency / target}, not the clamped
     * latency SCORE. The score saturates at zero from twice the target onward, so under a score
     * the difference between 2x and 10x over budget would vanish exactly where slowness starts to
     * matter most. The consumption keeps discriminating without bound.
     */
    @Test
    void M_RATE_USES_RAW_LATENCY_RATIO_slownessKeepsCostingPastTwiceTheTarget() {
        RewardSignals twiceTarget = new RewardSignals(false, 4000, "stop", 400, 200,
                0.0, null, 1.0, null);
        RewardSignals tenTimesTarget = new RewardSignals(false, 20_000, "stop", 400, 200,
                0.0, null, 1.0, null);

        // The COMPONENT is saturated - both read 0.0 - which is why the cycle cannot use it.
        assertThat(rate.compute(twiceTarget, "t").components()).containsEntry("latency", 0.0);
        assertThat(rate.compute(tenTimesTarget, "t").components()).containsEntry("latency", 0.0);

        assertThat(rate.compute(tenTimesTarget, "t").reward())
                .isLessThan(rate.compute(twiceTarget, "t").reward() / 3.0);
        // The shipped shape genuinely cannot tell them apart.
        assertThat(additive.compute(tenTimesTarget, "t").reward())
                .isCloseTo(additive.compute(twiceTarget, "t").reward(), EPS);
    }

    /**
     * M-DEFAULT-IS-ADDITIVE. The constructor that predates the switch, the properties record with
     * nothing set, and an explicit null all resolve to the shipped shape. The new shape is opt-in;
     * nothing about an untouched deployment changes.
     */
    @Test
    void M_DEFAULT_IS_ADDITIVE_theNewShapeIsOptInFromEveryDirection() {
        assertThat(RewardCompositionProperties.defaults().active())
                .isEqualTo(RewardComposition.ADDITIVE);
        assertThat(new RewardCompositionProperties(null).active())
                .isEqualTo(RewardComposition.ADDITIVE);
        assertThat(new RewardComputer(props()).composition()).isEqualTo(RewardComposition.ADDITIVE);
        assertThat(new RewardComputer(props(), (RewardCompositionProperties) null).composition())
                .isEqualTo(RewardComposition.ADDITIVE);

        RewardSignals s = fastAndCheap(0.0);
        assertThat(new RewardComputer(props()).compute(s, "t").reward())
                .isCloseTo(additive.compute(s, "t").reward(), EPS);
    }
}
