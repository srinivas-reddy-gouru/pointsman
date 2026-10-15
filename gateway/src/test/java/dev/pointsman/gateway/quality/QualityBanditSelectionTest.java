package dev.pointsman.gateway.quality;

import dev.pointsman.gateway.quality.policy.QualityPolicyDocument;
import dev.pointsman.gateway.quality.policy.QualityPolicySnapshot;
import dev.pointsman.gateway.quality.policy.QualityPolicyVersion;
import dev.pointsman.gateway.quality.policy.QualityPolicyVersionRepository;
import dev.pointsman.gateway.quality.policy.RegistryDigests;
import dev.pointsman.gateway.quality.routing.QualityGuardedStrategy;
import dev.pointsman.gateway.quality.routing.QualityLabelCounts;
import dev.pointsman.gateway.quality.routing.QualityRouteConstraint;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.RoutingOutcome;
import dev.pointsman.gateway.routing.bandit.BanditParameters;
import dev.pointsman.gateway.routing.bandit.BanditParametersRegistry;
import dev.pointsman.gateway.routing.bandit.BanditStrategy;
import dev.pointsman.gateway.routing.bandit.ExplorationProperties;
import dev.pointsman.gateway.routing.bandit.PolicyClient;
import dev.pointsman.gateway.routing.bandit.ThompsonSampling.Beta;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RoutingContext;
import dev.pointsman.gateway.routing.strategy.RoutingDecision;
import dev.pointsman.gateway.routing.strategy.WeightedRandomStrategy;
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
 * {@code selection: bandit} (15 Oct 2026): a quality profile may hand its QUALIFIED, already-filtered candidates to the
 * reward-learning bandit instead of ranking them by declared price. The bandit can prefer among them; it can never
 * widen them, and the decision still carries the quality boundary every fallback hop applies. Its id and sampling key
 * make the decision reward-correlatable; nothing here moves quality evidence into reward or reward into qualification.
 */
class QualityBanditSelectionTest {

    static final UUID ORG = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    static final Instant NOW = Instant.parse("2026-10-15T12:00:00Z");

    final ModelRegistry registry = TestRegistries.ofPricing(new PricingProperties(Map.of(
            "cheap-q", rate("0.00015", "0.0006"), "dear-q", rate("0.003", "0.015"),
            "base", rate("0.003", "0.015"), "unq", rate("0.00001", "0.00001"))));
    final QualityPolicySnapshot snapshot = new QualityPolicySnapshot(Mockito.mock(QualityPolicyVersionRepository.class),
            QualityProperties.defaults(), null);
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final BanditParametersRegistry parameters = new BanditParametersRegistry(Mockito.mock(PolicyClient.class), meters);
    final BanditStrategy bandit = new BanditStrategy(parameters, new WeightedRandomStrategy(), meters, null,
            new ExplorationProperties(0.0, null), 0.5);
    final RandomGenerator rng = RandomGenerator.of("L64X128MixRandom");
    final QualityGuardedStrategy strategy = new QualityGuardedStrategy(snapshot, registry,
            (org, profile, model) -> Optional.<QualityLabelCounts.Counts>empty(), meters, () -> NOW, () -> rng);

    static PricingProperties.ModelRate rate(String in, String out) {
        return new PricingProperties.ModelRate(new BigDecimal(in), new BigDecimal(out));
    }

    QualityPolicyDocument.Qualified q(String model) {
        return new QualityPolicyDocument.Qualified(model, "v1", UUID.randomUUID().toString(), "spec",
                RegistryDigests.of(registry.snapshot().entry(model)), NOW.plus(Duration.ofDays(10)));
    }

    long version;

    void install(String selection) {
        QualityPolicyDocument.Profile p = new QualityPolicyDocument.Profile("p", "support", true,
                new QualityPolicyDocument.Rubric("r", "1"), "base", List.of(), List.of(),
                new QualityPolicyDocument.Hints("none", List.of()), new QualityPolicyDocument.Pipeline("group_default", null),
                new QualityPolicyDocument.Exploration(0.0), List.of(q("cheap-q"), q("dear-q")), selection);
        QualityPolicyDocument doc = new QualityPolicyDocument(QualityPolicyDocument.SCHEMA, NOW.plus(Duration.ofDays(20)), List.of(p));
        long v = ++version;   // a snapshot only ever moves forward
        snapshot.install(new QualityPolicyVersion(v, QualityTestPolicies.canonical(doc, registry.snapshot()), "sha" + v,
                NOW.plus(Duration.ofDays(20)), "test", "test", null));
    }

    static RoutingContext ctx() {
        return RoutingContext.of("support", ORG.toString(), null, null, "support");
    }

    static List<RouteCandidate> cands(String... models) {
        return java.util.Arrays.stream(models).map(m -> RouteCandidate.of("vendor", m)).toList();
    }

    /** A posterior that makes {@code favoured} near-certain and every other arm near-hopeless. */
    void believe(String favoured, String... arms) {
        Map<String, Beta> betas = new HashMap<>();
        for (String a : arms) {
            String id = RouteCandidate.of("vendor", a).id();
            betas.put(id, a.equals(favoured) ? new Beta(999, 1) : new Beta(1, 999));
        }
        parameters.swap(new BanditParameters(3, Map.of(parameters.samplingKey(ORG.toString(), "chat"), betas),
                System.currentTimeMillis()));
    }

    double outcomes(String outcome) {
        return meters.counter("pointsman.quality.decisions", "outcome", outcome).count();
    }

    @Test
    void theBanditChoosesAmongQualifiedModelsAgainstThePriceRanking() {
        install(QualityPolicyDocument.Profile.SELECTION_BANDIT);
        strategy.setBandit(bandit);
        believe("dear-q", "cheap-q", "dear-q", "unq", "base");
        for (int i = 0; i < 20; i++) {
            RoutingDecision d = strategy.select(ctx(), cands("cheap-q", "dear-q", "unq", "base"));
            assertThat(d.candidate().model()).isEqualTo("dear-q");                 // learned, not the cheaper one
            assertThat(d.strategy()).isEqualTo(QualityGuardedStrategy.NAME);
            assertThat(d.provenance()).isEqualTo("quality:bandit:" + BanditStrategy.PROVENANCE_POSTERIOR);
            assertThat(d.samplingKey()).isEqualTo(parameters.samplingKey(ORG.toString(), "chat"));
            assertThat(d.constraint()).isInstanceOf(QualityRouteConstraint.class); // the boundary still binds every hop
            QualityRouteConstraint c = (QualityRouteConstraint) d.constraint();
            assertThat(c.banditSelection()).isTrue();
            assertThat(c.permits(RouteCandidate.of("vendor", "unq"))).isFalse();
            assertThat(c.loggedPropensity(d)).isNull();                            // a draw is never deterministic
        }
        assertThat(outcomes("bandit")).isEqualTo(20.0);
    }

    @Test
    void aPosteriorFavouringAnUnqualifiedModelCannotReachIt() {
        install(QualityPolicyDocument.Profile.SELECTION_BANDIT);
        strategy.setBandit(bandit);
        // The adversarial case: the learner is sure the cheapest UNQUALIFIED model is best, and the baseline next.
        believe("unq", "cheap-q", "dear-q", "unq", "base");
        for (int i = 0; i < 50; i++) {
            String served = strategy.select(ctx(), cands("unq", "base", "cheap-q", "dear-q")).candidate().model();
            assertThat(served).isIn("cheap-q", "dear-q");
        }
    }

    @Test
    void theDecisionIsRewardCorrelatableAndLogsItselfOnlyUnderBanditSelection() {
        install(QualityPolicyDocument.Profile.SELECTION_BANDIT);
        strategy.setBandit(bandit);
        believe("cheap-q", "cheap-q", "dear-q");
        RoutingDecision learned = strategy.select(ctx(), cands("cheap-q", "dear-q", "base"));
        assertThat(RoutingOutcome.learned(learned)).isTrue();
        RoutingOutcome o = RoutingOutcome.from(learned, 0L);
        assertThat(o.decisionId()).isEqualTo(learned.decisionId()).isNotNull();
        assertThat(o.samplingKey()).isEqualTo(learned.samplingKey());
        // The reward id is the bandit's own; the quality receipt keeps the constraint's id - two surfaces, never merged.
        assertThat(learned.decisionId()).isNotEqualTo(((QualityRouteConstraint) learned.constraint()).decisionId());

        install(QualityPolicyDocument.Profile.SELECTION_CHEAPEST);
        RoutingDecision priced = strategy.select(ctx(), cands("cheap-q", "dear-q", "base"));
        assertThat(RoutingOutcome.learned(priced)).isFalse();
        assertThat(RoutingOutcome.from(priced, 0L).decisionId()).isNull();
    }

    @Test
    void withoutTheFieldSelectionIsCheapestExactlyAsBefore() {
        install(null);
        strategy.setBandit(bandit);
        believe("dear-q", "cheap-q", "dear-q");
        RoutingDecision d = strategy.select(ctx(), cands("cheap-q", "dear-q", "base"));
        assertThat(d.candidate().model()).isEqualTo("cheap-q");
        assertThat(d.provenance()).isEqualTo("quality:qualified");
        assertThat(d.samplingKey()).isNull();
        assertThat(((QualityRouteConstraint) d.constraint()).loggedPropensity(d)).isEqualTo(1.0);
        assertThat(outcomes("bandit")).isZero();
    }

    @Test
    void noBanditWiredRanksByPriceAndCountsIt() {
        install(QualityPolicyDocument.Profile.SELECTION_BANDIT);
        RoutingDecision d = strategy.select(ctx(), cands("cheap-q", "dear-q", "base"));
        assertThat(d.candidate().model()).isEqualTo("cheap-q");
        assertThat(d.provenance()).isEqualTo("quality:qualified");
        assertThat(RoutingOutcome.learned(d)).isFalse();
        assertThat(outcomes("bandit_unavailable")).isEqualTo(1.0);
    }

    @Test
    void noQualifiedCandidateLeftServesTheBaselineNotTheBandit() {
        install(QualityPolicyDocument.Profile.SELECTION_BANDIT);
        strategy.setBandit(bandit);
        believe("unq", "unq", "base");
        RoutingDecision d = strategy.select(ctx(), cands("unq", "base"));
        assertThat(d.candidate().model()).isEqualTo("base");
        assertThat(d.provenance()).startsWith("quality:baseline:");
        assertThat(d.samplingKey()).isNull();
    }

    @Test
    void aProfileWithoutSelectionSerializesExactlyAsBeforeTheFieldExisted() {
        QualityPolicyDocument.Profile without = new QualityPolicyDocument.Profile("p", "support", true,
                new QualityPolicyDocument.Rubric("r", "1"), "base", List.of(), List.of(),
                new QualityPolicyDocument.Hints("none", List.of()), new QualityPolicyDocument.Pipeline("group_default", null),
                new QualityPolicyDocument.Exploration(0.0), List.of(q("cheap-q")));
        String canonical = QualityTestPolicies.canonical(
                new QualityPolicyDocument(QualityPolicyDocument.SCHEMA, NOW, List.of(without)), registry.snapshot());
        assertThat(canonical).doesNotContain("selection");
    }
}
