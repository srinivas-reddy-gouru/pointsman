package dev.pointsman.gateway.quality;

import dev.pointsman.gateway.exception.QualityPolicyUnavailableException;
import dev.pointsman.gateway.quality.adjudication.QualityEpochService;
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
import java.util.concurrent.atomic.AtomicReference;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The quality-guarded strategy against the routing half of the acceptance matrix. The policy is a real document
 * installed into a real snapshot; the registry is a real priced registry. Nothing here touches a database after the
 * install - the repository mock proves it.
 */
class QualityGuardedStrategyTest {

    static final UUID ORG_A = UUID.fromString("00000000-0000-0000-0000-00000000000a");
    static final UUID ORG_B = UUID.fromString("00000000-0000-0000-0000-00000000000b");
    static final Instant NOW = Instant.parse("2026-10-01T12:00:00Z");

    static final PricingProperties.ModelRate CHEAP = rate("0.00015", "0.0006");
    static final PricingProperties.ModelRate MID = rate("0.0005", "0.0015");
    static final PricingProperties.ModelRate DEAR = rate("0.003", "0.015");

    final ModelRegistry registry = TestRegistries.ofPricing(new PricingProperties(Map.of(
            "cheap-q", CHEAP, "mid-q", MID, "dear-q", DEAR, "base", DEAR, "base-fallback", MID, "unq", CHEAP)));
    final QualityPolicyVersionRepository repo = Mockito.mock(QualityPolicyVersionRepository.class);
    final QualityPolicySnapshot snapshot = new QualityPolicySnapshot(repo, QualityProperties.defaults(), null);
    final AtomicReference<Instant> clock = new AtomicReference<>(NOW);
    final Map<String, QualityLabelCounts.Counts> counts = new HashMap<>();
    final QualityLabelCounts countSource = ctx -> Optional.ofNullable(counts.get(ctx.model()));
    final RandomGenerator rng = RandomGenerator.of("L64X128MixRandom");
    final QualityGuardedStrategy strategy = new QualityGuardedStrategy(snapshot, registry, countSource,
            new SimpleMeterRegistry(), clock::get, () -> rng);

    static PricingProperties.ModelRate rate(String in, String out) {
        return new PricingProperties.ModelRate(new BigDecimal(in), new BigDecimal(out));
    }

    QualityPolicyDocument.Qualified q(String model, Instant expires) {
        return new QualityPolicyDocument.Qualified(model, "v1", UUID.randomUUID().toString(), "spec",
                RegistryDigests.of(registry.snapshot().entry(model)), expires);
    }

    QualityPolicyDocument.Profile profile(String id, boolean dflt, List<QualityPolicyDocument.Qualified> qualified,
                                          List<String> orgs, String hintTrust, List<String> hintTypes, double eps) {
        return new QualityPolicyDocument.Profile(id, "support", dflt, new QualityPolicyDocument.Rubric("r", "1"), "base",
                List.of("base-fallback"), orgs, new QualityPolicyDocument.Hints(hintTrust, hintTypes),
                new QualityPolicyDocument.Pipeline("group_default", null), new QualityPolicyDocument.Exploration(eps),
                qualified);
    }

    void install(long version, Instant expires, QualityPolicyDocument.Profile... profiles) {
        QualityPolicyDocument doc = new QualityPolicyDocument(QualityPolicyDocument.SCHEMA, expires, List.of(profiles));
        snapshot.install(new QualityPolicyVersion(version, dev.pointsman.gateway.quality.QualityTestPolicies.canonical(doc, registry.snapshot()), "sha" + version, expires,
                "test", "test", null));
    }

    static RoutingContext ctx(UUID org, String hint) {
        return RoutingContext.of("support", org.toString(), null, hint, "support");
    }

    static List<RouteCandidate> cands(String... models) {
        return java.util.Arrays.stream(models).map(m -> RouteCandidate.of("vendor", m)).toList();
    }

    @Test
    void aq26_noPolicyEverLoadedRefusesRatherThanGuessing() {
        assertThatThrownBy(() -> strategy.select(ctx(ORG_A, null), cands("cheap-q", "base")))
                .isInstanceOf(QualityPolicyUnavailableException.class)
                .extracting(e -> ((QualityPolicyUnavailableException) e).reason()).isEqualTo("policy_absent");
    }

    @Test
    void aq33_cheapestQualifiedWinsUndeclaredPriceRanksLastAndNoNameIsPrivileged() {
        install(1, NOW.plus(Duration.ofDays(30)), profile("p", true,
                List.of(q("dear-q", NOW.plusSeconds(86400)), q("cheap-q", NOW.plusSeconds(86400)),
                        q("mid-q", NOW.plusSeconds(86400))), List.of(), "none", List.of(), 0.0));
        RoutingDecision d = strategy.select(ctx(ORG_A, null), cands("dear-q", "mid-q", "cheap-q", "base", "unq"));
        assertThat(d.candidate().model()).isEqualTo("cheap-q");
        assertThat(d.provenance()).isEqualTo("quality:qualified");
        assertThat(d.constraint()).isInstanceOf(QualityRouteConstraint.class);
        QualityRouteConstraint c = (QualityRouteConstraint) d.constraint();
        assertThat(c.permits(RouteCandidate.of("vendor", "unq"))).isFalse();      // cheap but never qualified
        assertThat(c.permits(RouteCandidate.of("vendor", "base"))).isTrue();      // the declared baseline chain
        assertThat(c.permits(RouteCandidate.of("vendor", "base-fallback"))).isTrue();
        // The cheapest qualified one filtered out (budget, health...): the next cheapest QUALIFIED, not "unq".
        assertThat(strategy.select(ctx(ORG_A, null), cands("dear-q", "mid-q", "base", "unq")).candidate().model())
                .isEqualTo("mid-q");
    }

    @Test
    void aq33_aQualifiedModelWithoutADeclaredPriceRanksLastNotFree() {
        Map<String, PricingProperties.ModelRate> rates = new HashMap<>();
        rates.put("dear-q", DEAR);
        rates.put("base", DEAR);
        rates.put("free-q", new PricingProperties.ModelRate(null, null));   // in the registry, price undeclared
        ModelRegistry partlyPriced = TestRegistries.ofPricing(new PricingProperties(rates));
        QualityGuardedStrategy s = new QualityGuardedStrategy(snapshot, partlyPriced, countSource, null, clock::get, () -> rng);
        install(1, NOW.plus(Duration.ofDays(30)), profile("p", true, List.of(
                new QualityPolicyDocument.Qualified("free-q", "v1", "e", "s", RegistryDigests.of(partlyPriced.snapshot().entry("free-q")), NOW.plusSeconds(999)),
                new QualityPolicyDocument.Qualified("dear-q", "v1", "e", "s", RegistryDigests.of(partlyPriced.snapshot().entry("dear-q")), NOW.plusSeconds(999))),
                List.of(), "none", List.of(), 0.0));
        assertThat(s.select(ctx(ORG_A, null), cands("free-q", "dear-q", "base")).candidate().model()).isEqualTo("dear-q");
    }

    @Test
    void aq26_anExpiredPolicyServesTheDeclaredBaselineAndQualifiesNothing() {
        install(1, NOW.plusSeconds(60), profile("p", true, List.of(q("cheap-q", NOW.plusSeconds(86400))),
                List.of(), "none", List.of(), 0.0));
        clock.set(NOW.plusSeconds(120));
        RoutingDecision d = strategy.select(ctx(ORG_A, null), cands("cheap-q", "base"));
        assertThat(d.candidate().model()).isEqualTo("base");
        assertThat(d.provenance()).isEqualTo("quality:baseline:policy_expired");
        assertThat(d.constraint().permits(RouteCandidate.of("vendor", "cheap-q"))).isFalse();
    }

    @Test
    void expiredEvidenceAndRegistryDriftEachRemoveAQualifiedModel() {
        install(1, NOW.plus(Duration.ofDays(30)), profile("p", true, List.of(
                q("cheap-q", NOW.minusSeconds(1)),
                new QualityPolicyDocument.Qualified("mid-q", "v1", "e", "s", "digest-of-an-older-row", NOW.plusSeconds(86400))),
                List.of(), "none", List.of(), 0.0));
        RoutingDecision d = strategy.select(ctx(ORG_A, null), cands("cheap-q", "mid-q", "base"));
        assertThat(d.candidate().model()).isEqualTo("base");
        assertThat(d.provenance()).isEqualTo("quality:baseline:evidence_stale");
    }

    @Test
    void aq27_theBaselineFilteredOutUsesTheDeclaredFallbackThenRefuses() {
        install(1, NOW.plus(Duration.ofDays(30)), profile("p", true, List.of(), List.of(), "none", List.of(), 0.0));
        assertThat(strategy.select(ctx(ORG_A, null), cands("base-fallback", "unq")).candidate().model())
                .isEqualTo("base-fallback");
        assertThatThrownBy(() -> strategy.select(ctx(ORG_A, null), cands("unq", "cheap-q")))
                .isInstanceOf(QualityPolicyUnavailableException.class)
                .extracting(e -> ((QualityPolicyUnavailableException) e).reason()).isEqualTo("no_eligible_baseline");
    }

    @Test
    void anOrganizationOutsideTheProfileScopeGetsTheBaseline() {
        install(1, NOW.plus(Duration.ofDays(30)), profile("p", true, List.of(q("cheap-q", NOW.plusSeconds(86400))),
                List.of(ORG_A.toString()), "none", List.of(), 0.0));
        assertThat(strategy.select(ctx(ORG_A, null), cands("cheap-q", "base")).candidate().model()).isEqualTo("cheap-q");
        RoutingDecision other = strategy.select(ctx(ORG_B, null), cands("cheap-q", "base"));
        assertThat(other.candidate().model()).isEqualTo("base");
        assertThat(other.provenance()).isEqualTo("quality:baseline:profile_out_of_scope");
    }

    @Test
    void aq35_aCallerHintCannotSelectAProfileThatDoesNotTrustHints() {
        QualityPolicyDocument.Profile strict = profile("strict", true, List.of(q("dear-q", NOW.plusSeconds(86400))),
                List.of(), "none", List.of(), 0.0);
        QualityPolicyDocument.Profile lax = new QualityPolicyDocument.Profile("lax", "support", false,
                new QualityPolicyDocument.Rubric("r", "0"), "base", List.of(), List.of(),
                new QualityPolicyDocument.Hints("none", List.of("chat")), new QualityPolicyDocument.Pipeline("group_default", null),
                new QualityPolicyDocument.Exploration(0.0), List.of(q("cheap-q", NOW.plusSeconds(86400))));
        install(1, NOW.plus(Duration.ofDays(30)), strict, lax);
        // "chat" is a valid hint, but the lax profile does not trust caller hints: the mandatory default applies.
        assertThat(strategy.select(ctx(ORG_A, "chat"), cands("cheap-q", "dear-q", "base")).candidate().model())
                .isEqualTo("dear-q");
    }

    @Test
    void aTrustedHintSelectsOnlyItsOwnProfile() {
        QualityPolicyDocument.Profile dflt = profile("dflt", true, List.of(q("dear-q", NOW.plusSeconds(86400))),
                List.of(), "none", List.of(), 0.0);
        QualityPolicyDocument.Profile chat = new QualityPolicyDocument.Profile("chat", "support", false,
                new QualityPolicyDocument.Rubric("r", "1"), "base", List.of(), List.of(),
                new QualityPolicyDocument.Hints("caller", List.of("chat")), new QualityPolicyDocument.Pipeline("hint", null),
                new QualityPolicyDocument.Exploration(0.0), List.of(q("cheap-q", NOW.plusSeconds(86400))));
        install(1, NOW.plus(Duration.ofDays(30)), dflt, chat);
        assertThat(strategy.select(ctx(ORG_A, "chat"), cands("cheap-q", "dear-q", "base")).candidate().model()).isEqualTo("cheap-q");
        assertThat(strategy.select(ctx(ORG_A, "code"), cands("cheap-q", "dear-q", "base")).candidate().model()).isEqualTo("dear-q");
    }

    @Test
    void aq34_explorationStaysInsideTheQualifiedSetAndIsOffWhenCountsAreUnknown() {
        install(1, NOW.plus(Duration.ofDays(30)), profile("p", true,
                List.of(q("cheap-q", NOW.plusSeconds(86400)), q("dear-q", NOW.plusSeconds(86400))),
                List.of(), "none", List.of(), 0.2));
        // Counts unknown: exploration never runs; cost-first decides every time.
        for (int i = 0; i < 300; i++) {
            assertThat(strategy.select(ctx(ORG_A, null), cands("cheap-q", "dear-q", "unq", "base")).provenance())
                    .isEqualTo("quality:qualified");
        }
        counts.put("cheap-q", new QualityLabelCounts.Counts(5, 45));
        counts.put("dear-q", new QualityLabelCounts.Counts(45, 5));
        int explored = 0;
        int n = 4000;
        for (int i = 0; i < n; i++) {
            RoutingDecision d = strategy.select(ctx(ORG_A, null), cands("cheap-q", "dear-q", "unq", "base"));
            assertThat(d.candidate().model()).isIn("cheap-q", "dear-q");          // never unq, never base
            if (d.provenance().equals("quality:explore")) explored++;
        }
        assertThat((double) explored / n).isBetween(0.17, 0.23);                   // the declared share, bounded
    }

    @Test
    void aq31_selectionReadsNoStoreAfterTheSnapshotIsHeld() {
        install(1, NOW.plus(Duration.ofDays(30)), profile("p", true, List.of(q("cheap-q", NOW.plusSeconds(86400))),
                List.of(), "none", List.of(), 0.0));
        Mockito.clearInvocations(repo);
        for (int i = 0; i < 100; i++) {
            strategy.select(ctx(ORG_A, null), cands("cheap-q", "base"));
        }
        Mockito.verifyNoInteractions(repo);
    }

    @Test
    void aq26_anUnknownSchemaIsRejectedAndTheHeldPolicyStays() {
        install(3, NOW.plus(Duration.ofDays(30)), profile("p", true, List.of(q("cheap-q", NOW.plusSeconds(86400))),
                List.of(), "none", List.of(), 0.0));
        boolean installed = snapshot.install(new QualityPolicyVersion(4, "{\"schema\":\"pointsman.quality-policy/v9\"}",
                "x", NOW.plusSeconds(999), "t", "t", null));
        assertThat(installed).isFalse();
        assertThat(snapshot.current().orElseThrow().version()).isEqualTo(3);
        assertThat(snapshot.lastProblem()).isEqualTo("rejected_document");
        // Out of order: an older version cannot replace the held one.
        assertThat(snapshot.install(new QualityPolicyVersion(2, "{}", "y", NOW, "t", "t", null))).isFalse();
        assertThat(snapshot.current().orElseThrow().version()).isEqualTo(3);
    }

    @Test
    void theStoreGoingAwayKeepsTheHeldSnapshotUntilItsOwnExpiry() {
        install(5, NOW.plus(Duration.ofDays(1)), profile("p", true, List.of(q("cheap-q", NOW.plusSeconds(86400))),
                List.of(), "none", List.of(), 0.0));
        Mockito.when(repo.findFirstByStatusOrderByVersionDesc(QualityPolicyVersion.Status.ACTIVE))
                .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("db down"));
        snapshot.refresh();
        assertThat(snapshot.current().orElseThrow().version()).isEqualTo(5);
        assertThat(snapshot.lastProblem()).isEqualTo("store_unavailable");
        assertThat(strategy.select(ctx(ORG_A, null), cands("cheap-q", "base")).candidate().model()).isEqualTo("cheap-q");
        clock.set(NOW.plus(Duration.ofDays(2)));
        assertThat(strategy.select(ctx(ORG_A, null), cands("cheap-q", "base")).candidate().model()).isEqualTo("base");
    }

    @Test
    void aModelMissingFromTheRegistryIsNeverQualified() {
        install(1, NOW.plus(Duration.ofDays(30)), profile("p", true, List.of(
                new QualityPolicyDocument.Qualified("ghost", "v1", "e", "s", RegistryDigests.ABSENT, NOW.plusSeconds(999))),
                List.of(), "none", List.of(), 0.0));
        assertThat(strategy.select(ctx(ORG_A, null), cands("ghost", "base")).candidate().model()).isEqualTo("base");
    }

    @Test
    void betaSamplerIsAProperDistribution() {
        RandomGenerator r = RandomGenerator.of("L64X128MixRandom");
        double sum = 0;
        for (int i = 0; i < 20000; i++) sum += strategyBeta(r, 3, 7);
        assertThat(sum / 20000).isBetween(0.29, 0.31);
    }

    private static double strategyBeta(RandomGenerator r, double a, double b) {
        try {
            var m = QualityGuardedStrategy.class.getDeclaredMethod("beta", RandomGenerator.class, double.class, double.class);
            m.setAccessible(true);
            return (double) m.invoke(null, r, a, b);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    // ── review 07, R4: the pipeline is re-checked when serving, not only when promoting ─────────────────────────────

    @Test
    void r4_aPreRepairEntryWithNoBoundPipelineNeverServesAsQualified() {
        Instant later = NOW.plus(java.time.Duration.ofDays(5));
        QualityPolicyDocument doc = new QualityPolicyDocument(QualityPolicyDocument.SCHEMA, later,
                List.of(profile("p", true, List.of(q("cheap-q", later)), List.of(), "none", List.of(), 0.0)));
        snapshot.install(new QualityPolicyVersion(9, QualityEpochService.canonical(doc), "legacy", later, "t", "t", null));
        var c = strategy.constraintFor(ctx(UUID.randomUUID(), null), cands("cheap-q", "base"));
        assertThat(c.qualified()).isEmpty();
        assertThat(c.baselineReason()).isEqualTo("evidence_stale");
    }

    @Test
    void r4_aCascadeSwitchedOnAfterPromotionIsADifferentPipelineAtServeTime() {
        Instant later = NOW.plus(java.time.Duration.ofDays(5));
        install(10, later, profile("p", true, List.of(q("cheap-q", later)), List.of(), "none", List.of(), 0.0));
        assertThat(strategy.constraintFor(ctx(UUID.randomUUID(), null), cands("cheap-q", "base")).qualified())
                .containsExactly("cheap-q");
        strategy.setPipelines(new dev.pointsman.gateway.quality.policy.QualityPipelines(g -> "json-object"));
        var c = strategy.constraintFor(ctx(UUID.randomUUID(), null), cands("cheap-q", "base"));
        assertThat(c.qualified()).isEmpty();
        assertThat(c.baselineReason()).isEqualTo("evidence_stale");
    }

    // ── A7 (audit of 17 Oct 2026): exploration counts are bound to the request's own qualification ─────────────

    static dev.pointsman.gateway.quality.QualityEvent trustedLabel(UUID org, String decision, String model,
                                                                 String servingKey, boolean success) {
        return new dev.pointsman.gateway.quality.QualityEvent(org, dev.pointsman.gateway.quality.QualitySource.TRUSTED_VALIDATOR,
                "validator", decision, 0L, decision, model, "p", 1L, servingKey, "ek-" + decision, "r", "1",
                success ? dev.pointsman.gateway.quality.QualityOutcome.SUCCESS : dev.pointsman.gateway.quality.QualityOutcome.FAILURE,
                false, dev.pointsman.gateway.quality.QualityEvent.Status.OBSERVED,
                dev.pointsman.gateway.quality.QualityEvent.Lane.VOLUNTARY, null, null, "hash-" + decision, NOW, NOW);
    }

    @Test
    void a7_explorationReadsOnlyTheLabelsOfTheRequestsOwnQualificationAndNeverStaleCounts() {
        var events = Mockito.mock(dev.pointsman.gateway.quality.QualityEventRepository.class);
        List<dev.pointsman.gateway.quality.QualityEvent> stored = new java.util.ArrayList<>();
        Mockito.when(events.trustedForProfiles(Mockito.any(), Mockito.any(), Mockito.any()))
                .thenAnswer(inv -> List.copyOf(stored));
        var job = new dev.pointsman.gateway.quality.routing.QualityLabelCountsJob(events, snapshot,
                new SimpleMeterRegistry(), 10_000);
        List<QualityLabelCounts.Context> asked = new java.util.ArrayList<>();
        List<Optional<QualityLabelCounts.Counts>> answers = new java.util.ArrayList<>();
        QualityLabelCounts spy = c -> {
            asked.add(c);
            var a = job.trusted(c);
            answers.add(a);
            return a;
        };
        QualityGuardedStrategy s = new QualityGuardedStrategy(snapshot, registry, spy, new SimpleMeterRegistry(),
                clock::get, () -> rng);
        install(1, NOW.plus(Duration.ofDays(30)), profile("p", true,
                List.of(q("cheap-q", NOW.plusSeconds(86400)), q("dear-q", NOW.plusSeconds(86400))),
                List.of(), "none", List.of(), 1.0));   // epsilon 1: every request tries to explore

        // nothing published yet: exploration is unavailable and cost-first decides - never "zero failures"
        assertThat(s.select(ctx(ORG_A, null), cands("cheap-q", "dear-q", "base")).provenance())
                .isEqualTo("quality:qualified");
        assertThat(answers).isNotEmpty().allSatisfy(a -> assertThat(a).isEmpty());
        Map<String, String> v1 = new HashMap<>();
        asked.forEach(c -> v1.put(c.model(), c.servingKey()));
        assertThat(asked).allSatisfy(c -> assertThat(c.policyVersion()).isEqualTo(1L));

        // labels under v1's serving keys, plus fifty under an OLD qualification's key and three from another org
        for (int i = 0; i < 4; i++) {
            stored.add(trustedLabel(ORG_A, "v1-" + i, "cheap-q", v1.get("cheap-q"), i < 3));
        }
        for (int i = 0; i < 50; i++) {
            stored.add(trustedLabel(ORG_A, "old-" + i, "cheap-q", "serving-key-of-an-older-qualification", true));
        }
        for (int i = 0; i < 3; i++) {
            stored.add(trustedLabel(ORG_B, "b-" + i, "cheap-q", "org-b-key", false));
        }
        job.refresh();
        assertThat(job.trusted(new QualityLabelCounts.Context(1, ORG_A, "p", "cheap-q", v1.get("cheap-q"))))
                .contains(new QualityLabelCounts.Counts(3, 1));
        asked.clear();
        answers.clear();
        assertThat(s.select(ctx(ORG_A, null), cands("cheap-q", "dear-q", "base")).provenance())
                .isEqualTo("quality:explore");
        asked.forEach(c -> v1.put(c.model(), c.servingKey()));   // published now: exploration asked for every candidate
        assertThat(job.trusted(new QualityLabelCounts.Context(1, ORG_A, "p", "dear-q", v1.get("dear-q"))))
                .as("covered by this publication, no label yet").contains(new QualityLabelCounts.Counts(0, 0));

        // a re-qualification (new epochs, so a new profile digest) while the held counts are v1's: unavailable
        install(2, NOW.plus(Duration.ofDays(30)), profile("p", true,
                List.of(q("cheap-q", NOW.plusSeconds(86400)), q("dear-q", NOW.plusSeconds(86400))),
                List.of(), "none", List.of(), 1.0));
        asked.clear();
        answers.clear();
        assertThat(s.select(ctx(ORG_A, null), cands("cheap-q", "dear-q", "base")).provenance())
                .isEqualTo("quality:qualified");
        assertThat(answers).isNotEmpty().allSatisfy(a -> assertThat(a).isEmpty());
        Map<String, String> v2 = new HashMap<>();
        asked.forEach(c -> v2.put(c.model(), c.servingKey()));
        assertThat(v2.get("cheap-q")).as("the qualification is part of the key").isNotEqualTo(v1.get("cheap-q"));

        // refreshed under v2: v1's labels belong to v1's qualification and never steer v2's exploration
        job.refresh();
        assertThat(job.trusted(new QualityLabelCounts.Context(2, ORG_A, "p", "cheap-q", v2.get("cheap-q"))))
                .contains(new QualityLabelCounts.Counts(0, 0));
        assertThat(job.trusted(new QualityLabelCounts.Context(2, ORG_A, "p", "cheap-q", v1.get("cheap-q"))))
                .as("held for v1's key, so an old request pinned to v1 would be answered from its own labels")
                .contains(new QualityLabelCounts.Counts(3, 1));
    }
}
