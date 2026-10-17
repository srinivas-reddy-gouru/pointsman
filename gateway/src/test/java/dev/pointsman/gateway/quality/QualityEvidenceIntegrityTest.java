package dev.pointsman.gateway.quality;

import dev.pointsman.gateway.config.CatalogProperties;
import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.quality.adjudication.Adjudication;
import dev.pointsman.gateway.quality.adjudication.QualityEpoch;
import dev.pointsman.gateway.quality.adjudication.QualityEpochRepository;
import dev.pointsman.gateway.quality.adjudication.QualityEpochService;
import dev.pointsman.gateway.quality.policy.QualityPolicyService;
import dev.pointsman.gateway.quality.policy.QualityPolicySnapshot;
import dev.pointsman.gateway.quality.policy.QualityPolicyVersionRepository;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Source-derived counterexamples from review 07 (R3, R4) at the service layer, in-memory: no Spring, no database.
 * Each test states a property the evidence path must hold whatever the operator or an export bug submits. Written
 * BEFORE the repair and run red against it (evidence/repair-red); the repaired service must turn every one green
 * without relaxing any threshold.
 */
class QualityEvidenceIntegrityTest {

    static final String GROUP = "qsupport";
    final Map<UUID, QualityEpoch> store = new HashMap<>();
    final QualityEpochRepository epochs = mock(QualityEpochRepository.class);
    final AdminAuditor auditor = mock(AdminAuditor.class);
    final QualityEpochService service = new QualityEpochService(epochs, QualityProperties.defaults(), auditor);
    final AtomicReference<ModelRegistry> registry = new AtomicReference<>(registry("fam-x", "fam-b"));

    static ModelRegistry registry(String candFamily, String baseFamily) {
        return TestRegistries.seeded(new CatalogProperties(Map.of(
                "cand", new CatalogProperties.ModelMetadata("openai", candFamily, null, null, null, 8000, null, null),
                "base", new CatalogProperties.ModelMetadata("openai", baseFamily, null, null, null, 8000, null, null),
                "base2", new CatalogProperties.ModelMetadata("openai", "fam-c", null, null, null, 8000, null, null))),
                null, null, null, null);
    }

    @BeforeEach
    void repo() {
        when(epochs.save(any())).thenAnswer(inv -> {
            QualityEpoch e = inv.getArgument(0);
            if (e.getId() == null) ReflectionTestUtils.setField(e, "id", UUID.randomUUID());
            store.put(e.getId(), e);
            return e;
        });
        when(epochs.findById(any())).thenAnswer(inv -> Optional.ofNullable(store.get((UUID) inv.getArgument(0))));
        when(epochs.findBySpecSha256(anyString())).thenAnswer(inv -> store.values().stream()
                .filter(e -> e.getSpecSha256().equals(inv.getArgument(0))).findFirst());
        service.setRegistry(() -> registry.get().snapshot());
    }

    // ── fixtures ──────────────────────────────────────────────────────────────────────────────────────────────────

    static final int N = 300;

    /** A v2 spec with an explicit manifest: tasks t0..t(n-1) in the given groups, every model answers every task. */
    static Map<String, Object> spec(List<String> groups, int n, String baselineModel) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("schema", dev.pointsman.gateway.quality.adjudication.EvaluationSpec.SCHEMA);
        s.put("profile_id", "qs");
        s.put("rubric", Map.of("id", "fields", "version", "3"));
        s.put("baseline", Map.of("model", baselineModel, "model_version", "b1"));
        s.put("candidates", List.of(Map.of("model", "cand", "model_version", "c1")));
        s.put("groups", groups);
        s.put("q_min", 0.9);
        s.put("delta", 0.05);
        s.put("severe_max", 0.05);
        s.put("confidence", 0.95);
        s.put("method", "clopper-pearson-bonferroni-v1");
        s.put("design", "independent");
        s.put("evidence_ttl_days", 30);
        s.put("scope", Map.of("orgs", List.of()));
        s.put("pipeline", Map.of("task_source", "group_default", "task_types", List.of(), "baseline_fallbacks",
                List.of(), "cascade", "none"));
        s.put("illustrative", false);
        List<Map<String, Object>> tasks = new ArrayList<>();
        for (int i = 0; i < n; i++) tasks.add(Map.of("task_id", "t" + i, "group", groups.get(i % groups.size())));
        s.put("manifest", Map.of("tasks", tasks));
        return s;
    }

    static Map<String, Object> row(String task, String group, String model, String version, String outcome) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("task_id", task);
        r.put("group", group);
        r.put("model", model);
        r.put("model_version", version);
        r.put("outcome", outcome);
        r.put("severe", false);
        return r;
    }

    /** A complete batch: the candidate fails tasks >= candidateSuccesses, the baseline fails the last 5. */
    static List<Map<String, Object>> rows(List<String> groups, int n, int candidateSuccesses, String baselineModel) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String g = groups.get(i % groups.size());
            rows.add(row("t" + i, g, "cand", "c1", i < candidateSuccesses ? "success" : "failure"));
            rows.add(row("t" + i, g, baselineModel, "b1", i < n - 5 ? "success" : "failure"));
        }
        return rows;
    }

    static String batch(List<Map<String, Object>> rows) {
        return QualityEpochService.canonical(Map.of("schema", "pointsman.quality-eval-batch/v2", "rows", rows));
    }

    QualityEpoch register(Map<String, Object> spec) {
        return service.register(QualityEpochService.canonical(spec), "ops").epoch();
    }

    Adjudication.Verdict verdict(QualityEpoch e) {
        Adjudication a = service.result(e);
        return a.status() != Adjudication.Status.ADJUDICATED ? null : a.candidates().get("cand@c1").verdict();
    }

    // ── gateway review (17 Oct 2026): a repeated look is one whatever the spelling or the registration order ───────

    /** The keyset scan over adjudicated epochs, served from the in-memory store (only the tests below need it). Ordered
     *  as Postgres orders a uuid - unsigned, which is the hex text's order - never by Java's signed UUID.compareTo,
     *  under which half of all random ids sort below the nil cursor. */
    void keysetRepo() {
        when(epochs.findTop200ByProfileIdAndStatusAndIdGreaterThanOrderByIdAsc(anyString(), any(), any()))
                .thenAnswer(inv -> store.values().stream()
                        .filter(e -> e.getProfileId().equals(inv.getArgument(0)) && e.getStatus() == inv.getArgument(1)
                                && e.getId().toString().compareTo(inv.<UUID>getArgument(2).toString()) > 0)
                        .sorted(java.util.Comparator.comparing(e -> e.getId().toString())).limit(200).toList());
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> withTasks(Map<String, Object> spec, java.util.function.UnaryOperator<List<Map<String, Object>>> f) {
        List<Map<String, Object>> tasks = new ArrayList<>((List<Map<String, Object>>) ((Map<String, Object>) spec.get("manifest")).get("tasks"));
        spec.put("manifest", Map.of("tasks", f.apply(tasks)));
        return spec;
    }

    @Test
    void looks_aCorpusRegisteredTwiceBeforeEitherLookPromotesOnlyFromTheFirstAdjudicated() {
        keysetRepo();
        QualityEpoch a = register(spec(List.of("all"), N, "base"));
        QualityEpoch b = register(withTasks(spec(List.of("all"), N, "base"), t -> {
            java.util.Collections.reverse(t);
            return t;
        }));
        assertThat(b.getId()).isNotEqualTo(a.getId());
        assertThat(b.isRespecifiedAfterLook()).as("registration saw no look yet - the gap the review found").isFalse();
        QualityEpoch first = service.adjudicate(b.getId(), batch(rows(List.of("all"), N, N, "base")), "ops");
        QualityEpoch second = service.adjudicate(a.getId(), batch(rows(List.of("all"), N, N, "base")), "ops");
        assertThat(service.earlierLook(first)).as("the first adjudication is the first look").isEmpty();
        assertThat(service.earlierLook(second)).as("the second is a repeated look, whatever order they registered in")
                .contains(b.getId());
    }

    @Test
    void looks_everySpellingOfEveryComparedModelIsOneCorpus() {
        keysetRepo();
        QualityEpoch a = register(spec(List.of("all"), N, "base"));
        service.adjudicate(a.getId(), batch(rows(List.of("all"), N, N, "base")), "ops");
        for (List<String> models : List.of(List.of("base", "cand"), List.of("cand", "base"), List.of("cand", "base", "cand"))) {
            Map<String, Object> s = withTasks(spec(List.of("all"), N, "base"), t -> t.stream()
                    .map(x -> Map.<String, Object>of("task_id", x.get("task_id"), "group", x.get("group"), "models", models))
                    .toList());
            assertThat(register(s).isRespecifiedAfterLook()).as("models spelled %s", models).isTrue();
        }
    }

    // ── R3: the cohort must be the frozen one ─────────────────────────────────────────────────────────────────────

    @Test
    void r3_aCompleteFrozenCohortStillQualifies() {
        QualityEpoch e = register(spec(List.of("all"), N, "base"));
        QualityEpoch done = service.adjudicate(e.getId(), batch(rows(List.of("all"), N, N, "base")), "ops");
        assertThat(verdict(done)).isEqualTo(Adjudication.Verdict.QUALIFIED);
    }

    @Test
    void r3_droppingTheFailedRowsDoesNotYieldEvidence() {
        // the true cohort: 30 candidate failures; the export drops them (and nothing else counts them)
        QualityEpoch e = register(spec(List.of("all"), N, "base"));
        List<Map<String, Object>> rows = new ArrayList<>(rows(List.of("all"), N, N - 30, "base"));
        rows.removeIf(r -> "cand".equals(r.get("model")) && "failure".equals(r.get("outcome")));
        QualityEpoch done = service.adjudicate(e.getId(), batch(rows), "ops");
        assertThat(done.getResultStatus()).isEqualTo("REFUSED");
        assertThat(service.result(done).refusal()).contains("missing from the batch");
    }

    @Test
    void r3_anExplicitMissingRowKeepsTheCohortHonestlyIncomplete() {
        QualityEpoch e = register(spec(List.of("all"), N, "base"));
        List<Map<String, Object>> rows = new ArrayList<>(rows(List.of("all"), N, N, "base"));
        rows.set(0, row("t0", "all", "cand", "c1", "missing"));
        assertThat(verdict(service.adjudicate(e.getId(), batch(rows), "ops"))).isEqualTo(Adjudication.Verdict.INCOMPLETE);
    }

    @Test
    void r3_aSubstitutedTaskIdentityIsRefusedEvenWithTheSameCount() {
        QualityEpoch e = register(spec(List.of("all"), N, "base"));
        List<Map<String, Object>> rows = new ArrayList<>(rows(List.of("all"), N, N, "base"));
        rows.set(0, row("t-unknown", "all", "cand", "c1", "success"));
        QualityEpoch done = service.adjudicate(e.getId(), batch(rows), "ops");
        assertThat(done.getResultStatus()).isEqualTo("REFUSED");
        assertThat(service.result(done).refusal()).contains("not in the frozen manifest");
    }

    @Test
    void r3_aTaskMovedAcrossSubgroupsIsRefused() {
        QualityEpoch e = register(spec(List.of("en", "fr"), N, "base"));
        List<Map<String, Object>> rows = new ArrayList<>(rows(List.of("en", "fr"), N, N, "base"));
        rows.set(0, row("t0", "fr", "cand", "c1", "success"));     // t0 is an "en" task in the manifest
        QualityEpoch done = service.adjudicate(e.getId(), batch(rows), "ops");
        assertThat(done.getResultStatus()).isEqualTo("REFUSED");
        assertThat(service.result(done).refusal()).contains("group");
    }

    @Test
    void r3_anOmittedModelIsRefusedNotJustInsufficient() {
        QualityEpoch e = register(spec(List.of("all"), N, "base"));
        List<Map<String, Object>> rows = new ArrayList<>(rows(List.of("all"), N, N, "base"));
        rows.removeIf(r -> "base".equals(r.get("model")));
        QualityEpoch done = service.adjudicate(e.getId(), batch(rows), "ops");
        assertThat(done.getResultStatus()).isEqualTo("REFUSED");
    }

    @Test
    void r3_aCallerAssertedCorpusHashIsCheckedNotTrusted() {
        Map<String, Object> s = spec(List.of("all"), N, "base");
        s.put("corpus_sha256", "a".repeat(64));                    // not the manifest's digest
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> register(s)).isInstanceOfSatisfying(
                QualityRefusal.class, e -> assertThat(e.code()).isEqualTo("spec_invalid"));
    }

    @Test
    void r3_aLegacyV1SpecCannotBeRegistered() {
        Map<String, Object> s = spec(List.of("all"), N, "base");
        s.put("schema", "pointsman.quality-eval-spec/v1");
        s.remove("manifest");
        s.put("corpus_sha256", "c".repeat(64));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> register(s)).isInstanceOfSatisfying(
                QualityRefusal.class, e -> assertThat(e.code()).isEqualTo("spec_invalid"));
    }

    @Test
    void r3_anAuditWindowMustBeRegisteredBeforeItOpens() {
        Map<String, Object> s = spec(List.of("all"), N, "base");
        s.remove("manifest");
        s.put("audit_window", Map.of("from", Instant.now().minusSeconds(3600).toString(),
                "to", Instant.now().plusSeconds(3600).toString()));
        s.put("scope", Map.of("orgs", List.of(UUID.randomUUID().toString())));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> register(s)).isInstanceOfSatisfying(
                QualityRefusal.class, e -> assertThat(e.code()).isEqualTo("window_already_open"));
    }

    // ── R4: promotion binds the EVALUATED identity, baseline and pipeline ────────────────────────────────────────

    QualityPolicyService policy(String cascadeVerifier) {
        RoutingProperties routing = new RoutingProperties(List.of(), "openai", Map.of(GROUP, new RoutingProperties.ModelGroup(
                "quality-guarded", List.of(new RoutingProperties.Candidate("openai", "cand", 1),
                new RoutingProperties.Candidate("openai", "base", 1), new RoutingProperties.Candidate("openai", "base2", 1)))));
        ModelRegistry reg = mock(ModelRegistry.class);
        when(reg.snapshot()).thenAnswer(inv -> registry.get().snapshot());
        QualityPolicySnapshot snapshot = new QualityPolicySnapshot(mock(QualityPolicyVersionRepository.class),
                QualityProperties.defaults(), null);
        QualityPolicyService p = new QualityPolicyService(mock(QualityPolicyVersionRepository.class), epochs, service, reg,
                () -> routing, snapshot, auditor, null, QualityProperties.defaults(), Instant::now);
        p.setCascadeVerifier(g -> cascadeVerifier);
        return p;
    }

    static String draft(String epochId, String baseline) {
        Map<String, Object> profile = new LinkedHashMap<>();
        profile.put("id", "qs");
        profile.put("group", GROUP);
        profile.put("default_for_group", true);
        profile.put("rubric", Map.of("id", "fields", "version", "3"));
        profile.put("baseline", baseline);
        profile.put("baseline_fallbacks", List.of());
        profile.put("orgs", List.of());
        profile.put("hints", Map.of("trust", "none", "task_types", List.of()));
        profile.put("pipeline", Map.of("task_source", "group_default"));
        profile.put("exploration", Map.of("epsilon", 0.0));
        profile.put("qualified", List.of(Map.of("model", "cand", "model_version", "c1", "epoch_id", epochId)));
        return QualityEpochService.canonical(Map.of("schema", "pointsman.quality-policy/v1",
                "expires_at", Instant.now().plusSeconds(86_400 * 10).toString(), "profiles", List.of(profile)));
    }

    String qualifiedEpoch() {
        QualityEpoch e = register(spec(List.of("all"), N, "base"));
        lastEpoch = null;
        QualityEpoch done = service.adjudicate(e.getId(), batch(rows(List.of("all"), N, N, "base")), "ops");
        assertThat(verdict(done)).isEqualTo(Adjudication.Verdict.QUALIFIED);
        lastEpoch = done.getId().toString();
        return lastEpoch;
    }

    @Test
    void r4_theEvaluatedContractPromotes() {
        assertThat(policy("none").preview(draft(qualifiedEpoch(), "base")).valid()).isTrue();
    }

    @Test
    void r4_aRegistryRepointBeforeTheFirstPromotionVoidsTheEvidence() {
        String epoch = qualifiedEpoch();
        registry.set(registry("fam-y", "fam-b"));                   // alias "cand" now answers from another upstream
        var preview = policy("none").preview(draft(epoch, "base"));
        assertThat(preview.valid()).isFalse();
        assertThat(preview.errors().toString()).contains("changed since it was evaluated");
    }

    @Test
    void r4_aDifferentBaselineThanTheEvaluatedOneIsRefused() {
        var preview = policy("none").preview(draft(qualifiedEpoch(), "base2"));
        assertThat(preview.valid()).isFalse();
        assertThat(preview.errors().toString()).contains("evaluated against baseline");
    }

    @Test
    void r4_aCascadeVerifierTheEvaluationDidNotRunIsADifferentPipeline() {
        var preview = policy("json-object").preview(draft(qualifiedEpoch(), "base"));
        assertThat(preview.valid()).isFalse();
        assertThat(preview.errors().toString()).contains("pipeline");
    }

    @Test
    void r4_aPriceChangeAloneDoesNotVoidAnswerQualityEvidence() {
        String epoch = qualifiedEpoch();
        registry.set(TestRegistries.seeded(new CatalogProperties(Map.of(
                "cand", new CatalogProperties.ModelMetadata("openai", "fam-x", null, new java.math.BigDecimal("9.99"), null, 8000, null, null),
                "base", new CatalogProperties.ModelMetadata("openai", "fam-b", null, new java.math.BigDecimal("1.00"), null, 8000, null, null),
                "base2", new CatalogProperties.ModelMetadata("openai", "fam-c", null, null, null, 8000, null, null))),
                null, null, null, null));
        assertThat(policy("none").preview(draft(epoch, "base")).errors()).isEmpty();
    }

    @Test
    void r4_theRegistryMovingBetweenRegistrationAndTheBatchRefusesAdjudication() {
        QualityEpoch e = register(spec(List.of("all"), N, "base"));
        registry.set(registry("fam-y", "fam-b"));
        QualityEpoch done = service.adjudicate(e.getId(), batch(rows(List.of("all"), N, N, "base")), "ops");
        assertThat(done.getResultStatus()).isEqualTo("REFUSED");
        assertThat(service.result(done).refusal()).contains("registry");
    }

    // ── review 10, C1: the evaluated BASELINE identity binds while serving, not only at promotion ───────────────

    /** Serves the bound policy from a real snapshot through the real strategy, reading the live registry. */
    dev.pointsman.gateway.quality.routing.QualityRouteConstraint serveAfterPromotion(String epoch) {
        var preview = policy("none").preview(draft(epoch, "base"));
        assertThat(preview.errors()).isEmpty();
        QualityPolicySnapshot snapshot = new QualityPolicySnapshot(mock(QualityPolicyVersionRepository.class),
                QualityProperties.defaults(), null);
        snapshot.install(new dev.pointsman.gateway.quality.policy.QualityPolicyVersion(1,
                QualityEpochService.canonical(preview.bound()), "s", preview.bound().expiresAt(), "t", "t", null));
        this.servingSnapshot = snapshot;
        this.boundDocument = QualityEpochService.canonical(preview.bound());
        return route();
    }

    QualityPolicySnapshot servingSnapshot;
    String boundDocument;

    dev.pointsman.gateway.quality.routing.QualityRouteConstraint route() {
        ModelRegistry live = mock(ModelRegistry.class);
        when(live.snapshot()).thenAnswer(inv -> registry.get().snapshot());
        var strategy = new dev.pointsman.gateway.quality.routing.QualityGuardedStrategy(servingSnapshot, live,
                dev.pointsman.gateway.quality.routing.QualityLabelCounts.NONE, null, Instant::now,
                () -> java.util.random.RandomGenerator.of("L64X128MixRandom"));
        return strategy.constraintFor(dev.pointsman.gateway.routing.strategy.RoutingContext.of(GROUP, null, null, null,
                GROUP), List.of(dev.pointsman.gateway.routing.strategy.RouteCandidate.of("openai", "cand"),
                dev.pointsman.gateway.routing.strategy.RouteCandidate.of("openai", "base")));
    }

    @Test
    void c1_aBaselineRepointedAfterPromotionStalesTheEvidenceWhileServing() {
        assertThat(serveAfterPromotion(qualifiedEpoch()).qualified()).containsExactly("cand");
        registry.set(registry("fam-x", "fam-b-REPOINTED"));                       // same alias, other upstream
        var c = route();
        assertThat(c.qualified()).as("cand was qualified against the OLD baseline only").isEmpty();
        assertThat(c.baselineReason()).isEqualTo("evidence_stale");
        // a snapshot refresh (re-install of the same document) does not resurrect it
        servingSnapshot.install(new dev.pointsman.gateway.quality.policy.QualityPolicyVersion(2, boundDocument, "s2",
                Instant.now().plusSeconds(86_400), "t", "t", null));
        assertThat(route().qualified()).isEmpty();
    }

    String lastEpoch;

    @Test
    void c1_aBaselinePriceChangeAloneKeepsTheEvidence() {
        lastEpoch = qualifiedEpoch();
        assertThat(serveAfterPromotion(lastEpoch).qualified()).containsExactly("cand");
        registry.set(TestRegistries.seeded(new CatalogProperties(Map.of(
                "cand", new CatalogProperties.ModelMetadata("openai", "fam-x", null, null, null, 8000, null, null),
                "base", new CatalogProperties.ModelMetadata("openai", "fam-b", null, new java.math.BigDecimal("7.77"), null, 8000, null, null),
                "base2", new CatalogProperties.ModelMetadata("openai", "fam-c", null, null, null, 8000, null, null))),
                null, null, null, null));
        assertThat(route().qualified()).containsExactly("cand");
    }
}
