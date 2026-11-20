package dev.pointsman.gateway.quality;

import dev.pointsman.gateway.quality.adjudication.QualityEpoch;
import dev.pointsman.gateway.quality.adjudication.QualityEpochRepository;
import dev.pointsman.gateway.quality.adjudication.QualityEpochService;
import dev.pointsman.gateway.quality.policy.QualityPolicyService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Review 10, C3: the one-adjudication promise on REAL Postgres (migrated by the real V57-V60) with REAL transactions.
 * Two finalizations are held by a barrier AFTER both have read the same REGISTERED epoch - the exact window of the
 * original race - and released together. Sequential tests cannot prove this property; this one does.
 */
@SpringBootTest(properties = {"pointsman.test.context-fork=quality-finalization-race", "pointsman.quality.enabled=true",
        "pointsman.routing.groups.race-group.strategy=quality-guarded",
        "pointsman.routing.groups.race-group.candidates[0].provider=openai",
        "pointsman.routing.groups.race-group.candidates[0].model=gpt-4o-mini",
        "pointsman.routing.groups.race-group.candidates[1].provider=openai",
        "pointsman.routing.groups.race-group.candidates[1].model=gpt-4o"})
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
@org.springframework.context.annotation.Import(dev.pointsman.gateway.testsupport.CounterStorePresentConfig.class)
class QualityEpochFinalizationRaceTest {

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", PG::getJdbcUrl);
        r.add("spring.datasource.username", PG::getUsername);
        r.add("spring.datasource.password", PG::getPassword);
        r.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        r.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        r.add("spring.flyway.enabled", () -> "true");
        r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    }

    @Autowired QualityEpochService service;
    @Autowired QualityEpochRepository epochs;
    @Autowired QualityPolicyService policies;
    @Autowired JdbcTemplate jdbc;

    @AfterEach
    void probeOff() {
        service.setFinalizationProbe(null);
    }

    static String json(Object o) {
        return QualityEpochService.canonical(o);
    }

    /** A complete batch for QualityTestPolicies.spec; {@code failures} candidate tasks fail (changes the verdict). */
    static String batch(int failures) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            rows.add(Map.of("task_id", "t" + i, "group", "all", "model", "gpt-4o-mini", "model_version", "2024-07-18",
                    "outcome", i < failures ? "failure" : "success", "severe", false));
            rows.add(Map.of("task_id", "t" + i, "group", "all", "model", "gpt-4o", "model_version", "2024-08-06",
                    "outcome", i < 295 ? "success" : "failure", "severe", false));
        }
        return json(Map.of("schema", "pointsman.quality-eval-batch/v2", "rows", rows));
    }

    QualityEpoch register(String profile) {
        return service.register(json(QualityTestPolicies.spec(profile, "none")), "ops").epoch();
    }

    record Outcome(QualityEpoch epoch, QualityRefusal refusal) {
    }

    /** Runs two finalizations that BOTH read REGISTERED before either writes. */
    List<Outcome> race(java.util.function.Supplier<QualityEpoch> a, java.util.function.Supplier<QualityEpoch> b)
            throws Exception {
        CyclicBarrier bothRead = new CyclicBarrier(2);
        service.setFinalizationProbe(() -> {
            try {
                bothRead.await(20, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException("the two finalizations did not overlap", e);
            }
        });
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Outcome>> fs = List.of(pool.submit(() -> run(a)), pool.submit(() -> run(b)));
            List<Outcome> out = new ArrayList<>();
            for (Future<Outcome> f : fs) out.add(f.get(60, TimeUnit.SECONDS));
            return out;
        } finally {
            pool.shutdownNow();
        }
    }

    static Outcome run(java.util.function.Supplier<QualityEpoch> s) {
        try {
            return new Outcome(s.get(), null);
        } catch (QualityRefusal r) {
            return new Outcome(null, r);
        }
    }

    int adjudicationAudits(QualityEpoch e) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM admin_audit_events WHERE action = 'quality.epoch.adjudicate' "
                + "AND target_id = ?", Integer.class, e.getId().toString());
    }

    @Test
    void c3_twoDifferentBatchesRacingExactlyOneWinsTheOtherGetsADefinedConflict() throws Exception {
        QualityEpoch e = register("race-diff");
        String winnerOrLoserA = batch(0);
        String winnerOrLoserB = batch(30);
        List<Outcome> out = race(() -> service.adjudicate(e.getId(), winnerOrLoserA, "a"),
                () -> service.adjudicate(e.getId(), winnerOrLoserB, "b"));
        assertThat(out.stream().filter(o -> o.epoch() != null)).hasSize(1);
        Outcome lost = out.stream().filter(o -> o.refusal() != null).findFirst().orElseThrow();
        assertThat(lost.refusal().code()).isEqualTo("epoch_already_adjudicated");
        assertThat(lost.refusal().getMessage()).contains("same_batch=false");
        QualityEpoch stored = epochs.findById(e.getId()).orElseThrow();
        QualityEpoch won = out.stream().filter(o -> o.epoch() != null).findFirst().orElseThrow().epoch();
        assertThat(stored.getBatchSha256()).isEqualTo(won.getBatchSha256());       // the winner's verdict, unaltered
        assertThat(stored.getResult()).isEqualTo(won.getResult());
        assertThat(adjudicationAudits(e)).isEqualTo(1);                            // the loser left no success record
    }

    @Test
    void c3_theSameBatchTwiceAtOnceIsOneAdjudicationAndAnIdentifiedDuplicate() throws Exception {
        QualityEpoch e = register("race-same");
        String same = batch(0);
        List<Outcome> out = race(() -> service.adjudicate(e.getId(), same, "a"), () -> service.adjudicate(e.getId(), same, "b"));
        assertThat(out.stream().filter(o -> o.epoch() != null)).hasSize(1);
        assertThat(out.stream().filter(o -> o.refusal() != null).findFirst().orElseThrow().refusal().getMessage())
                .contains("same_batch=true");
        assertThat(adjudicationAudits(e)).isEqualTo(1);
        // and sequentially afterwards: the same defined conflict
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.adjudicate(e.getId(), batch(30), "c"))
                .isInstanceOfSatisfying(QualityRefusal.class, r -> assertThat(r.getMessage()).contains("same_batch=false"));
    }

    @Test
    void c3_competingAuditSealsFinalizeOnce() throws Exception {
        Map<String, Object> spec = QualityTestPolicies.spec("race-seal", "none");
        spec.remove("manifest");
        Instant from = Instant.now().plusSeconds(1);
        Instant to = from.plusMillis(1200);
        spec.put("audit_window", Map.of("from", from.toString(), "to", to.toString()));
        spec.put("scope", Map.of("orgs", List.of(java.util.UUID.randomUUID().toString())));
        QualityEpoch e = service.register(json(spec), "ops").epoch();
        Thread.sleep(Math.max(0, to.toEpochMilli() - System.currentTimeMillis()) + 200);
        List<Outcome> out = race(() -> service.sealAuditWindow(e.getId(), from, to, "a"),
                () -> service.sealAuditWindow(e.getId(), from, to, "b"));
        assertThat(out.stream().filter(o -> o.epoch() != null)).hasSize(1);
        assertThat(out.stream().filter(o -> o.refusal() != null).findFirst().orElseThrow().refusal().code())
                .isEqualTo("epoch_already_adjudicated");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM admin_audit_events WHERE action = "
                + "'quality.epoch.seal_audit_window' AND target_id = ?", Integer.class, e.getId().toString())).isEqualTo(1);
    }

    @Test
    void c3_aPromotionDuringAnUncommittedFinalizationSeesNoVerdict() throws Exception {
        QualityEpoch e = register("race-promote");
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        service.setFinalizationProbe(() -> {
            held.countDown();
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Future<QualityEpoch> finalizing = pool.submit(() -> service.adjudicate(e.getId(), batch(0), "a"));
        assertThat(held.await(20, TimeUnit.SECONDS)).isTrue();
        Map<String, Object> doc = Map.of("schema", "pointsman.quality-policy/v1",
                "expires_at", Instant.now().plusSeconds(864_000).toString(),
                "profiles", List.of(QualityTestPolicies.profile("race-promote", "race-group", e.getId().toString())));
        var preview = policies.preview(json(doc));
        assertThat(preview.errors().toString()).contains("is not adjudicated");      // never a half-written verdict
        release.countDown();
        assertThat(finalizing.get(30, TimeUnit.SECONDS).getStatus()).isEqualTo(QualityEpoch.Status.ADJUDICATED);
        pool.shutdownNow();
    }
}
