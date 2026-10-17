package dev.pointsman.gateway.quality;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.quality.policy.QualityPolicyDocument;
import dev.pointsman.gateway.quality.policy.QualityPolicySnapshot;
import dev.pointsman.gateway.quality.policy.QualityPolicyVersion;
import dev.pointsman.gateway.quality.policy.QualityPolicyVersionRepository;
import dev.pointsman.gateway.quality.policy.RegistryDigests;
import dev.pointsman.gateway.quality.routing.QualityCostSelector;
import dev.pointsman.gateway.quality.routing.QualityGuardedStrategy;
import dev.pointsman.gateway.quality.routing.QualityLabelCounts;
import dev.pointsman.gateway.quality.routing.QualityRouteConstraint;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.RoutingOutcome;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RoutingContext;
import dev.pointsman.gateway.routing.strategy.RoutingDecision;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code selection: cost} (16 Oct 2026): Thompson sampling on each qualified model's OBSERVED cost of a successful
 * answer, started from declared prices. Day one it ranks exactly as the prices do; it moves when the bill says a
 * model costs more than its price suggests (verbosity, reasoning tokens) or keeps failing, and it comes back when that
 * stops - always inside the qualified set.
 */
class QualityCostSelectionTest {

    static final UUID ORG = UUID.fromString("00000000-0000-0000-0000-00000000000c");
    static final Instant NOW = Instant.parse("2026-10-16T12:00:00Z");
    static final String P = "p";

    final ModelRegistry registry = TestRegistries.ofPricing(new PricingProperties(Map.of(
            "cheap", rate("0.00025", "0.002"), "mid", rate("0.001", "0.005"), "dear", rate("0.003", "0.015"),
            "base", rate("0.003", "0.015"), "unq", rate("0.00001", "0.00001"))));
    final RandomGenerator rng = java.util.random.RandomGeneratorFactory.<RandomGenerator>of("L64X128MixRandom").create(20261016L);
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final QualityCostSelector selector = new QualityCostSelector(meters, () -> rng);
    final List<RouteCandidate> group = cands("cheap", "dear", "mid");

    static PricingProperties.ModelRate rate(String in, String out) {
        return new PricingProperties.ModelRate(new BigDecimal(in), new BigDecimal(out));
    }

    /** One arm of the test's single provider (review 17 Oct 2026, F2: the sampler's state is per arm). */
    static RouteCandidate arm(String model) {
        return RouteCandidate.of("vendor", model);
    }

    static List<RouteCandidate> cands(String... models) {
        return java.util.Arrays.stream(models).map(m -> RouteCandidate.of("vendor", m)).toList();
    }

    RegistrySnapshot reg() {
        return registry.snapshot();
    }

    double share(String model, int draws, String... eligible) {
        int hit = 0;
        for (int i = 0; i < draws; i++) {
            if (selector.choose(ORG, P, cands(eligible), reg(), 1000).model().equals(model)) hit++;
        }
        return hit / (double) draws;
    }

    /** One served answer of {@code completion} tokens on a 1000-token prompt. */
    void serve(String model, int completion) {
        selector.served(ORG, P, group, arm(model), new Usage(1000, completion, 1000 + completion), reg(), 1000);
    }

    @Test
    void dayOneItRanksAsTheDeclaredPricesDoWithASmallProbe() {
        // The prior is deliberately uncertain (ln m ~ N(0, 0.7) worth 3 observations), so a model at 3x the declared
        // price is still tried a few percent of the time on day one (~4% here): that probe is what lets it notice
        // when the ranking turns. A model at 10x is practically never tried.
        double cheap = share("cheap", 2000, "dear", "mid", "cheap");
        assertThat(cheap).isBetween(0.92, 0.995);
        assertThat(share("dear", 2000, "dear", "cheap")).isLessThan(0.005);
    }

    @Test
    void whenTheBillSaysTheCheapModelCostsMoreItMovesAndComesBackWhenThatStops() {
        for (int i = 0; i < 100; i++) {      // ordinary use: everyone answers in ~200 tokens
            serve("cheap", 200);
            serve("mid", 200);
        }
        assertThat(share("cheap", 300, "cheap", "mid")).isGreaterThan(0.95);
        // (a fresh selector below: the same story from a known starting point)
        // an upstream update: the cheap model now writes 20x as much (its price is unchanged, so a price rule stays)
        QualityCostSelector fresh = new QualityCostSelector(meters, () -> rng);
        for (int i = 0; i < 60; i++) {
            fresh.served(ORG, P, group, arm("cheap"), new Usage(1000, 4000, 5000), reg(), 1000);   // 0.25 + 8.0 = 8.25 m$
            fresh.served(ORG, P, group, arm("mid"), new Usage(1000, 200, 1200), reg(), 1000);      // 1.0 + 1.0 = 2.0 m$
        }
        int mid = 0;
        for (int i = 0; i < 300; i++) {
            if (fresh.choose(ORG, P, cands("cheap", "mid"), reg(), 1000).model().equals("mid")) mid++;
        }
        assertThat(mid / 300.0).isGreaterThan(0.95);
        // the update is rolled back: cheap answers in 200 tokens again; forgetting lets the evidence turn
        for (int i = 0; i < 400; i++) {
            fresh.served(ORG, P, group, arm("cheap"), new Usage(1000, 200, 1200), reg(), 1000);
            fresh.served(ORG, P, group, arm("mid"), new Usage(1000, 200, 1200), reg(), 1000);
        }
        int cheap = 0;
        for (int i = 0; i < 300; i++) {
            if (fresh.choose(ORG, P, cands("cheap", "mid"), reg(), 1000).model().equals("cheap")) cheap++;
        }
        assertThat(cheap / 300.0).isGreaterThan(0.95);
    }

    @Test
    void aModelThatKeepsFailingIsLeftBecauseEveryFailureIsPaidAgainOnTheFallback() {
        for (int i = 0; i < 40; i++) {
            selector.failed(ORG, P, group, arm("cheap"));
            serve("mid", 200);
        }
        assertThat(share("mid", 300, "cheap", "mid")).isGreaterThan(0.9);
    }

    @Test
    void aModelWithoutADeclaredPriceRanksLastNeverAsFree() {
        Map<String, PricingProperties.ModelRate> rates = new HashMap<>();
        rates.put("dear", rate("0.003", "0.015"));
        rates.put("free", new PricingProperties.ModelRate(null, null));
        ModelRegistry partly = TestRegistries.ofPricing(new PricingProperties(rates));
        assertThat(selector.choose(ORG, P, cands("free", "dear"), partly.snapshot(), 1000).model()).isEqualTo("dear");
    }

    @Test
    void stateIsPerOrganisationAndProfile() {
        QualityCostSelector s = new QualityCostSelector(meters, () -> rng);
        for (int i = 0; i < 60; i++) {
            s.served(ORG, P, group, arm("cheap"), new Usage(1000, 4000, 5000), reg(), 1000);
        }
        assertThat(s.snapshot(ORG, P)).containsKey("vendor:cheap");
        assertThat(s.snapshot(ORG, "other")).isEmpty();
        assertThat(s.snapshot(UUID.randomUUID(), P)).isEmpty();
    }

    // ── feedback floor (labels can only remove a qualified model) ─────────────────

    @Test
    void labelsConfidentlyBelowTheFloorRemoveAModelAndOnlyThatModel() {
        for (int i = 0; i < 12; i++) {
            selector.labelled(ORG, P, "cheap", false);
            selector.labelled(ORG, P, "mid", true);
        }
        assertThat(selector.belowFloor(ORG, P, "cheap", 0.8)).isTrue();
        assertThat(selector.belowFloor(ORG, P, "mid", 0.8)).isFalse();
        for (int i = 0; i < 100; i++) {
            assertThat(selector.choose(ORG, P, cands("cheap", "mid"), reg(), 1000, 0.8).model()).isEqualTo("mid");
        }
        // without a floor the labels are ignored: the cheap model is chosen as before
        assertThat(share("cheap", 300, "cheap", "mid")).isGreaterThan(0.9);
        // another organisation's labels never touch this one
        assertThat(selector.belowFloor(UUID.randomUUID(), P, "cheap", 0.8)).isFalse();
    }

    @Test
    void withManyEvenlyLabelledModelsEachCanStillBeJudged() {
        // the defect of the first rule: ten models labelled in turn, all wrong - every one must be judged below the floor
        List<String> ten = java.util.stream.IntStream.range(0, 10).mapToObj(i -> "m" + i).toList();
        for (int r = 0; r < 40; r++) {
            for (String m : ten) selector.labelled(ORG, P, m, false);
        }
        for (String m : ten) assertThat(selector.belowFloor(ORG, P, m, 0.8)).as(m).isTrue();
    }

    @Test
    void tooFewLabelsOrAnUnclearRateNeverRemoveAModel() {
        for (int i = 0; i < 5; i++) selector.labelled(ORG, P, "cheap", false);   // 5 < MIN_LABELS
        assertThat(selector.belowFloor(ORG, P, "cheap", 0.8)).isFalse();
        QualityCostSelector s = new QualityCostSelector(meters, () -> rng);
        for (int i = 0; i < 20; i++) s.labelled(ORG, P, "cheap", i % 10 != 0);   // 90% right: not below 0.8
        assertThat(s.belowFloor(ORG, P, "cheap", 0.8)).isFalse();
    }

    @Test
    void aRemovedModelIsReadmittedAsOtherLabelsAgeItsEvidence() {
        for (int i = 0; i < 12; i++) selector.labelled(ORG, P, "cheap", false);
        assertThat(selector.belowFloor(ORG, P, "cheap", 0.8)).isTrue();
        int n = 0;
        while (selector.belowFloor(ORG, P, "cheap", 0.8) && n < 500) {
            selector.labelled(ORG, P, "mid", true);
            n++;
        }
        // own labels age by 0.95, so 12 failures weigh (1-0.95^12)/0.05 ~ 9.2; each label on ANOTHER model ages them by
        // 0.995, so ln(8/9.2)/ln(0.995) ~ 28 labels later it falls under MIN_LABELS and is probed again
        assertThat(n).isBetween(20, 40);
    }

    @Test
    void whenEveryQualifiedModelIsBelowTheFloorTheBaselineServes() {
        installWithFloor(0.8);
        strategy.setCostSelector(selector);
        for (int i = 0; i < 30; i++) {   // interleaved: each model's own evidence survives the others' labels
            for (String m : List.of("cheap", "mid", "dear")) selector.labelled(ORG, P, m, false);
        }
        // every qualified model is outside the request's boundary (F1, 17 Oct 2026: the exclusion is the boundary's,
        // not the cost choice's), so the declared baseline serves on the typed baseline path
        RoutingDecision d = strategy.select(ctx(), cands("unq", "cheap", "mid", "dear", "base"));
        assertThat(d.candidate().model()).isEqualTo("base");
        assertThat(d.provenance()).isEqualTo("quality:baseline:feedback_floor");
        assertThat(((QualityRouteConstraint) d.constraint()).baselineReason()).isEqualTo("feedback_floor");
        assertThat(((QualityRouteConstraint) d.constraint()).feedbackExcluded()).containsExactlyInAnyOrder("cheap", "mid", "dear");
        // and the baseline's own labels never exclude it: the declared baseline is the explicit exception
        for (int i = 0; i < 60; i++) {   // all four interleaved: each tends to 1/(1-0.95*0.995^3) ~ 15.6 >= MIN_LABELS
            for (String m : List.of("cheap", "mid", "dear", "base")) selector.labelled(ORG, P, m, false);
        }
        RoutingDecision all = strategy.select(ctx(), cands("unq", "cheap", "mid", "dear", "base"));
        assertThat(all.candidate().model()).isEqualTo("base");
        assertThat(all.provenance()).isEqualTo("quality:baseline:feedback_floor");
        assertThat(meters.counter("pointsman.quality.decisions", "outcome", "baseline_feedback_floor").count())
                .isEqualTo(2.0);
    }

    @Test
    void theStrategyAppliesTheProfilesFloor() {
        installWithFloor(0.8);
        strategy.setCostSelector(selector);
        for (int i = 0; i < 12; i++) selector.labelled(ORG, P, "cheap", false);
        for (int i = 0; i < 40; i++) {
            assertThat(strategy.select(ctx(), cands("cheap", "mid", "dear", "base")).candidate().model())
                    .isNotEqualTo("cheap");
        }
    }

    void installWithFloor(double floor) {
        QualityPolicyDocument.Profile p = new QualityPolicyDocument.Profile(P, "support", true,
                new QualityPolicyDocument.Rubric("r", "1"), "base", List.of(), List.of(),
                new QualityPolicyDocument.Hints("none", List.of()), new QualityPolicyDocument.Pipeline("group_default", null),
                new QualityPolicyDocument.Exploration(0.0), List.of(q("cheap"), q("mid"), q("dear")),
                QualityPolicyDocument.Profile.SELECTION_COST, floor);
        QualityPolicyDocument doc = new QualityPolicyDocument(QualityPolicyDocument.SCHEMA, NOW.plus(Duration.ofDays(20)), List.of(p));
        long v = ++version;
        snapshot.install(new QualityPolicyVersion(v, QualityTestPolicies.canonical(doc, registry.snapshot()), "sha" + v,
                NOW.plus(Duration.ofDays(20)), "test", "test", null));
    }

    // ── through the quality-guarded strategy ─────────────────────────────────────

    final QualityPolicySnapshot snapshot = new QualityPolicySnapshot(Mockito.mock(QualityPolicyVersionRepository.class),
            QualityProperties.defaults(), null);
    final QualityGuardedStrategy strategy = new QualityGuardedStrategy(snapshot, registry,
            (org, profile, model) -> Optional.<QualityLabelCounts.Counts>empty(), meters, () -> NOW, () -> rng);
    long version;

    QualityPolicyDocument.Qualified q(String model) {
        return new QualityPolicyDocument.Qualified(model, "v1", UUID.randomUUID().toString(), "spec",
                RegistryDigests.of(registry.snapshot().entry(model)), NOW.plus(Duration.ofDays(10)));
    }

    void install(String selection) {
        QualityPolicyDocument.Profile p = new QualityPolicyDocument.Profile(P, "support", true,
                new QualityPolicyDocument.Rubric("r", "1"), "base", List.of(), List.of(),
                new QualityPolicyDocument.Hints("none", List.of()), new QualityPolicyDocument.Pipeline("group_default", null),
                new QualityPolicyDocument.Exploration(0.0), List.of(q("cheap"), q("mid"), q("dear")), selection);
        QualityPolicyDocument doc = new QualityPolicyDocument(QualityPolicyDocument.SCHEMA, NOW.plus(Duration.ofDays(20)), List.of(p));
        long v = ++version;
        snapshot.install(new QualityPolicyVersion(v, QualityTestPolicies.canonical(doc, registry.snapshot()), "sha" + v,
                NOW.plus(Duration.ofDays(20)), "test", "test", null));
    }

    static RoutingContext ctx() {
        return RoutingContext.of("support", ORG.toString(), null, null, "support");
    }

    @Test
    void theStrategyAsksTheSelectorOnlyAboutQualifiedCandidatesAndTheDecisionTeachesNoLearner() {
        install(QualityPolicyDocument.Profile.SELECTION_COST);
        strategy.setCostSelector(selector);
        // make "unq" (unqualified, nearly free) irresistible on price and "cheap" expensive in practice
        for (int i = 0; i < 60; i++) {
            selector.served(ORG, P, group, arm("cheap"), new Usage(1000, 4000, 5000), reg(), 1000);
            selector.served(ORG, P, group, arm("mid"), new Usage(1000, 200, 1200), reg(), 1000);
        }
        for (int i = 0; i < 50; i++) {
            RoutingDecision d = strategy.select(ctx(), cands("unq", "cheap", "mid", "dear", "base"));
            assertThat(d.candidate().model()).isIn("cheap", "mid", "dear", "base").isNotEqualTo("unq");
            assertThat(d.provenance()).isEqualTo("quality:cost");
            assertThat(d.samplingKey()).isNull();
            QualityRouteConstraint c = (QualityRouteConstraint) d.constraint();
            assertThat(c.costSelection()).isTrue();
            assertThat(c.permits(RouteCandidate.of("vendor", "unq"))).isFalse();
            assertThat(c.loggedPropensity(d)).isNull();
            assertThat(RoutingOutcome.learned(d)).isFalse();
            assertThat(RoutingOutcome.from(d, 0L).decisionId()).isNull();
        }
        assertThat(meters.counter("pointsman.quality.decisions", "outcome", "cost").count()).isEqualTo(50.0);
    }

    @Test
    void theDeclaredBaselineIsACandidateSoADearerQualifiedModelIsNeverForced() {
        // only "dear" is qualified; the baseline "mid-base" is cheaper (the classify/Kimi shape of the follow-up study)
        ModelRegistry reg2 = TestRegistries.ofPricing(new PricingProperties(Map.of(
                "dear", rate("0.003", "0.015"), "mid-base", rate("0.0005", "0.0015"))));
        QualityPolicySnapshot snap2 = new QualityPolicySnapshot(Mockito.mock(QualityPolicyVersionRepository.class),
                QualityProperties.defaults(), null);
        QualityGuardedStrategy s2 = new QualityGuardedStrategy(snap2, reg2,
                (org, profile, model) -> Optional.<QualityLabelCounts.Counts>empty(), meters, () -> NOW, () -> rng);
        s2.setCostSelector(selector);
        QualityPolicyDocument.Profile p = new QualityPolicyDocument.Profile(P, "support", true,
                new QualityPolicyDocument.Rubric("r", "1"), "mid-base", List.of(), List.of(),
                new QualityPolicyDocument.Hints("none", List.of()), new QualityPolicyDocument.Pipeline("group_default", null),
                new QualityPolicyDocument.Exploration(0.0),
                List.of(new QualityPolicyDocument.Qualified("dear", "v1", UUID.randomUUID().toString(), "spec",
                        RegistryDigests.of(reg2.snapshot().entry("dear")), NOW.plus(Duration.ofDays(10)))),
                QualityPolicyDocument.Profile.SELECTION_COST);
        QualityPolicyDocument doc = new QualityPolicyDocument(QualityPolicyDocument.SCHEMA, NOW.plus(Duration.ofDays(20)), List.of(p));
        snap2.install(new QualityPolicyVersion(1, QualityTestPolicies.canonical(doc, reg2.snapshot()), "sha1",
                NOW.plus(Duration.ofDays(20)), "test", "test", null));
        int base = 0;
        for (int i = 0; i < 200; i++) {
            RoutingDecision d = s2.select(ctx(), cands("dear", "mid-base"));
            assertThat(d.provenance()).isEqualTo("quality:cost");
            if (d.candidate().model().equals("mid-base")) base++;
        }
        assertThat(base / 200.0).isGreaterThan(0.9);
    }

    @Test
    void withoutASelectorACostProfileRanksByPriceAndCountsIt() {
        install(QualityPolicyDocument.Profile.SELECTION_COST);
        RoutingDecision d = strategy.select(ctx(), cands("dear", "mid", "cheap", "base"));
        assertThat(d.candidate().model()).isEqualTo("cheap");
        assertThat(d.provenance()).isEqualTo("quality:qualified");
        assertThat(meters.counter("pointsman.quality.decisions", "outcome", "cost_unavailable").count()).isEqualTo(1.0);
    }

    @Test
    void aStateKeyIsReadBackByTheSameRulesThatWroteIt() {
        java.util.UUID org = java.util.UUID.randomUUID();
        assertThat(QualityCostSelector.describe(dev.pointsman.gateway.routing.bandit.CostObjectiveScope.scopeOf(
                org.toString(), "cheap|group")))
                .isEqualTo(new QualityCostSelector.ScopeName("group", org.toString(), "cheap|group"));
        assertThat(QualityCostSelector.describe(dev.pointsman.gateway.routing.bandit.CostObjectiveScope.scopeOf(null, "g")))
                .isEqualTo(new QualityCostSelector.ScopeName("group", "_anon", "g"));
        assertThat(QualityCostSelector.describe(QualityCostSelector.key(org, "extract")))
                .isEqualTo(new QualityCostSelector.ScopeName("profile", org.toString(), "extract"));
        assertThat(QualityCostSelector.describe(QualityCostSelector.key(null, "extract")))
                .as("a profile serving every organisation belongs to no tenant")
                .isEqualTo(new QualityCostSelector.ScopeName("profile", null, "extract"));
        QualityCostSelector s = new QualityCostSelector(new SimpleMeterRegistry(), () -> java.util.random.RandomGenerator.of("L64X128MixRandom"));
        s.failedObservedIn("group|b|g", arm("m"));
        s.failedObservedIn("-|p", arm("m"));
        assertThat(s.scopes()).containsExactly("-|p", "group|b|g");
    }
}
