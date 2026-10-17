package dev.pointsman.gateway.quality;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.quality.routing.QualityCostSelector;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.random.RandomGenerator;
import java.util.random.RandomGeneratorFactory;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * F3 (review 17 Oct 2026): a DECLARED zero price is a price, a MISSING price is not. The registry contract permits zero
 * for a deliberately free model ({@code RegistryAdminService}); the cost sampler must rank it as free, record its
 * successes and failures, and never take the logarithm of zero or invent a positive floor - while a model with no
 * declared price still ranks last and is never treated as free.
 *
 * <p>Declared semantics, pinned here: the score is the sampled cost per completed call; a known zero price scores 0, an
 * unknown price scores worst; on an exact score tie the higher posterior success wins, then candidate order. A free
 * model's reliability protection is that success estimate plus the router's health filter, breaker and fallback ladder.
 *
 * <p>The helpers below are the only lines that name the sampler's API, so the assertions stay identical when the
 * state becomes provider-arm keyed (F2).
 */
class FreePriceCostSelectorTest {

    static final String SCOPE = "group|t1|cheap-chat";

    final ModelRegistry registry = TestRegistries.ofPricing(new PricingProperties(Map.of(
            "free", rate("0", "0"), "free-b", rate("0", "0"), "paid", rate("0.001", "0.002"),
            "in-free", rate("0", "0.001"), "out-free", rate("0.001", "0"), "dear", rate("0.01", "0.03"),
            "paid-b", rate("0.001", "0.002"))));
    final RandomGenerator rng = RandomGeneratorFactory.<RandomGenerator>of("L64X128MixRandom").create(20261017L);
    final QualityCostSelector selector = new QualityCostSelector(new SimpleMeterRegistry(), () -> rng);

    static PricingProperties.ModelRate rate(String in, String out) {
        return new PricingProperties.ModelRate(new BigDecimal(in), new BigDecimal(out));
    }

    RegistrySnapshot reg() {
        return registry.snapshot();
    }

    // ── the API seam ──────────────────────────────────────────────────────────────────────────

    static RouteCandidate arm(String model) {
        return RouteCandidate.of("vendor", model);
    }

    String choose(String... models) {
        List<RouteCandidate> cands = java.util.Arrays.stream(models).map(FreePriceCostSelectorTest::arm).toList();
        return selector.chooseIn(SCOPE, cands, reg(), 100).model();
    }

    static List<RouteCandidate> arms(List<String> models) {
        return models.stream().map(FreePriceCostSelectorTest::arm).toList();
    }

    void serve(List<String> group, String model, Usage usage) {
        selector.servedIn(SCOPE, arms(group), arm(model), usage, reg(), 100);
    }

    void fail(List<String> group, String model) {
        selector.failedIn(SCOPE, arms(group), arm(model));
    }

    void observe(String model, Usage usage) {
        selector.observedIn(SCOPE, arm(model), usage, reg(), 100);
    }

    /** {n, mean ln m, success mean} for one model's arm, or null when the sampler holds no state for it. */
    double[] state(String model) {
        return selector.snapshotOf(SCOPE).get(arm(model).id());
    }

    // ── ranking ──────────────────────────────────────────────────────────────────────────────

    int wins(String model, int draws, String... eligible) {
        int hit = 0;
        for (int i = 0; i < draws; i++) {
            if (choose(eligible).equals(model)) hit++;
        }
        return hit;
    }

    @Test
    void f3_aDeclaredFreeModelBeatsAPaidOne() {
        assertThat(wins("free", 200, "paid", "free")).isEqualTo(200);
    }

    @Test
    void f3_anUnknownPriceIsNeverFree() {
        assertThat(wins("paid", 200, "unpriced", "paid")).as("unknown ranks behind a known price").isEqualTo(200);
        assertThat(wins("free", 200, "unpriced", "free")).as("and behind a known zero price").isEqualTo(200);
        assertThat(wins("dear", 200, "unpriced", "dear")).as("even a dear one").isEqualTo(200);
    }

    @Test
    void f3_oneZeroRateIsStillAPositivePrice() {
        // input-only zero: (100 x 0 + 256 x 0.001)/1000; output-only zero: (100 x 0.001 + 256 x 0)/1000; both price far
        // below "dear" and above the all-zero model
        assertThat(wins("in-free", 200, "dear", "in-free")).isGreaterThanOrEqualTo(195);
        assertThat(wins("out-free", 200, "dear", "out-free")).isGreaterThanOrEqualTo(195);
        assertThat(wins("free", 200, "in-free", "out-free", "free")).isEqualTo(200);
    }

    @Test
    void f3_allFreeCandidatesTieDeterministicallyAndTheMoreReliableWins() {
        assertThat(wins("free", 50, "free", "free-b")).as("an exact tie with equal state keeps candidate order")
                .isEqualTo(50);
        List<String> group = List.of("free", "free-b");
        for (int i = 0; i < 20; i++) {
            fail(group, "free");
        }
        assertThat(wins("free-b", 50, "free", "free-b")).as("a free model that keeps failing loses the tie").isEqualTo(50);
    }

    @Test
    void f3_unknownPricesTieOnReliabilityToo() {
        List<String> group = List.of("unpriced", "unpriced-b");
        for (int i = 0; i < 20; i++) {
            fail(group, "unpriced");
        }
        assertThat(wins("unpriced-b", 50, "unpriced", "unpriced-b")).isEqualTo(50);
    }

    // ── observation ──────────────────────────────────────────────────────────────────────────

    static boolean finite(double[] s) {
        for (double v : s) {
            if (!Double.isFinite(v)) return false;
        }
        return true;
    }

    @Test
    void f3_aFreeModelsSuccessesAndFailuresAreRecordedWithFiniteState() {
        List<String> group = List.of("free", "paid");
        for (int i = 0; i < 50; i++) {
            serve(group, "free", new Usage(100, 50, 150));
            if (i % 25 == 0) {
                fail(group, "free");
            }
        }
        double[] s = state("free");
        assertThat(s).as("the free model's arm exists").isNotNull();
        assertThat(finite(s)).isTrue();
        assertThat(s[0]).as("no cost multiplier is learned from a zero estimate").isZero();
        assertThat(s[1]).isZero();
        assertThat(s[2]).as("50 successes, 2 failures: the success estimate rose above the 0.9 prior").isGreaterThan(0.9);
        // and it still beats a paid model
        assertThat(wins("free", 100, "paid", "free")).isEqualTo(100);
    }

    @Test
    void f3_aDirectObservationOfAFreeModelRecordsSuccessWithoutALogOfZero() {
        for (int i = 0; i < 30; i++) {
            observe("free", new Usage(100, 50, 150));
        }
        double[] s = state("free");
        assertThat(s).isNotNull();
        assertThat(finite(s)).isTrue();
        assertThat(s[0]).isZero();
        assertThat(s[2]).isGreaterThan(0.9);
    }

    @Test
    void f3_aZeroRealisedCostOnAPricedModelIsNotTurnedIntoAFabricatedMultiplier() {
        // in-free charges only output; an answer with zero completion tokens really cost 0 - there is no ratio to learn
        List<String> group = List.of("in-free", "dear");
        for (int i = 0; i < 10; i++) {
            serve(group, "in-free", new Usage(100, 0, 100));
        }
        double[] s = state("in-free");
        assertThat(s).isNotNull();
        assertThat(finite(s)).isTrue();
        assertThat(s[0]).as("no 1e-9 floor: the multiplier is left untouched").isZero();
        assertThat(s[1]).isZero();
        assertThat(s[2]).isGreaterThan(0.9);
    }

    @Test
    void f3_anUnknownPriceRecordsReliabilityOnly() {
        List<String> group = List.of("unpriced", "paid");
        for (int i = 0; i < 10; i++) {
            serve(group, "unpriced", new Usage(100, 50, 150));
        }
        double[] s = state("unpriced");
        assertThat(s).isNotNull();
        assertThat(finite(s)).isTrue();
        assertThat(s[0]).isZero();
        assertThat(s[2]).isGreaterThan(0.9);
        assertThat(wins("paid", 100, "unpriced", "paid")).as("still never treated as free").isEqualTo(100);
    }

    @Test
    void f3_theCostStateReadSaysWhatEachArmsPriceIs() {
        choose("free", "paid", "unpriced");
        Map<String, QualityCostSelector.ArmView> byModel = new java.util.HashMap<>();
        selector.arms(SCOPE).forEach(a -> byModel.put(a.model(), a));
        assertThat(byModel.get("free").price()).isEqualTo(QualityCostSelector.PRICE_FREE);
        assertThat(byModel.get("free").costVsDeclared()).as("no multiplier for a free arm").isNull();
        assertThat(byModel.get("unpriced").price()).isEqualTo(QualityCostSelector.PRICE_UNKNOWN);
        assertThat(byModel.get("unpriced").costVsDeclared()).isNull();
        assertThat(byModel.get("paid").price()).isEqualTo(QualityCostSelector.PRICE_DECLARED);
        assertThat(byModel.get("paid").costVsDeclared()).as("the prior: as declared").isEqualTo(1.0);
        assertThat(byModel.values()).allSatisfy(a -> assertThat(a.provider()).isEqualTo("vendor"));
    }

    // ── an arm with no observations of its own (finding N1, Phase E 17 Oct 2026) ─────────────────

    /** The paid model's realised cost is a fifth of its estimate (short answers against the 256-token nominal). */
    void serveCheaplyAsDeclared(List<String> group, String model, int times) {
        for (int i = 0; i < times; i++) {
            serve(group, model, new Usage(100, 0, 100));   // in-free charges output only: prompt-only usage is cheap
        }
    }

    @Test
    void n1_anEquallyPricedMemberWithNoObservationsIsStillTried() {
        // two deployments of one price; only the first has been observed, at well under its estimate
        List<String> group = List.of("paid", "paid-b");
        for (int i = 0; i < 30; i++) {
            serve(group, "paid", new Usage(10, 20, 30));
        }
        // judged at the declared price times the GROUP's observed multiplier, the unobserved twin is a fair candidate,
        // not "as declared" against an observed member that costs a fifth of that
        assertThat(wins("paid-b", 300, "paid", "paid-b")).as("tried, not starved (0 of 300 before)").isBetween(30, 270);
    }

    @Test
    void n1_aCheaperMemberAddedLaterIsNotStarvedByTheObservedMembersLowMultiplier() {
        List<String> group = List.of("dear", "paid");
        for (int i = 0; i < 30; i++) {
            serve(group, "dear", new Usage(10, 20, 30));
        }
        // paid is ten times cheaper than dear at declared prices; dear's bill came in far under its estimate
        assertThat(wins("paid", 200, "dear", "paid")).isGreaterThanOrEqualTo(180);
    }

    @Test
    void n1_withNoObservationsAnywhereTheDeclaredPricesStillDecide() {
        assertThat(wins("paid", 200, "dear", "paid")).isGreaterThanOrEqualTo(190);
    }

    @Test
    void f3_repeatedMixedObservationsKeepEveryArmFinite() {
        List<String> group = List.of("free", "in-free", "out-free", "paid", "unpriced");
        for (int i = 0; i < 2000; i++) {
            String m = group.get(i % group.size());
            if (i % 7 == 0) {
                fail(group, m);
            } else {
                serve(group, m, new Usage(i % 3 == 0 ? 0 : 100, i % 5 == 0 ? 0 : 50, 150));
            }
            choose("free", "in-free", "out-free", "paid", "unpriced");
        }
        for (String m : group) {
            assertThat(state(m)).as(m).isNotNull();
            assertThat(finite(state(m))).as(m).isTrue();
        }
    }
}
