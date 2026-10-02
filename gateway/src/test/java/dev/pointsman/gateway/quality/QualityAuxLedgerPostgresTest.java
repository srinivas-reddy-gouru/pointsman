package dev.pointsman.gateway.quality;

import dev.pointsman.gateway.quality.auxiliary.QualityAuxAttempt;
import dev.pointsman.gateway.quality.auxiliary.QualityAuxLedger;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The operator account on REAL Postgres, migrated by the real V57/V58/V59 (AQ37, AQ38, AQ44). Since the review-07
 * repair (R2) every attempt reserves ITS OWN bound; the fixtures below pass the amount the pre-repair tests used as
 * the fixed reservation, and the R2 tests at the end vary bound, ceiling and allowance independently. Two ledger instances on
 * separate connection sources stand in for two replicas: the cap must hold across them, and a NEW instance (a restart)
 * must see what the old one spent.
 */
@Testcontainers(disabledWithoutDocker = true)
class QualityAuxLedgerPostgresTest {

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    final AtomicReference<Instant> clock = new AtomicReference<>(Instant.parse("2026-10-01T12:00:00Z"));

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())
                .locations("classpath:db/migration").load().migrate();
    }

    @BeforeEach
    void clean() {
        JdbcTemplate j = jdbc();
        j.update("DELETE FROM quality_aux_attempts");
        j.update("DELETE FROM quality_aux_accounts");
    }

    static JdbcTemplate jdbc() {
        return new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
    }

    /** The bound the next reserve() calls use: what the pre-repair fixtures called the fixed reservation. */
    long bound;
    /** The per-attempt ceiling (max-attempt-micros) when a test sets one above the bound. */
    long ceiling;

    QualityAuxLedger replica(long maxCalls, long maxSpend, long maxUnknown, int maxConcurrent, long reservation) {
        this.bound = reservation;
        DriverManagerDataSource ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        QualityProperties props = new Binder(new MapConfigurationPropertySource(Map.of(
                "pointsman.quality.aux.enabled", "true",
                "pointsman.quality.aux.account-id", "ops-eval",
                "pointsman.quality.aux.max-calls", String.valueOf(maxCalls),
                "pointsman.quality.aux.max-spend-micros", String.valueOf(maxSpend),
                "pointsman.quality.aux.max-unknown-micros", String.valueOf(maxUnknown),
                "pointsman.quality.aux.max-concurrent", String.valueOf(maxConcurrent),
                "pointsman.quality.aux.max-attempt-micros", String.valueOf(Math.max(reservation, ceiling)),
                "pointsman.quality.aux.reservation-timeout-ms", "60000")))
                .bindOrCreate("pointsman.quality", QualityProperties.class);
        QualityAuxLedger l = new QualityAuxLedger(new JdbcTemplate(ds), new TransactionTemplate(new DataSourceTransactionManager(ds)),
                props, new SimpleMeterRegistry(), clock::get);
        l.ensureAccount();
        return l;
    }

    @Test
    void aq37_twoReplicasRacingForTheLastUnitsNeverOversubscribe() throws Exception {
        QualityAuxLedger a = replica(50, 1_000_000_000, 0, 256, 1000);
        QualityAuxLedger b = replica(50, 1_000_000_000, 0, 256, 1000);
        ExecutorService pool = Executors.newFixedThreadPool(16);
        CountDownLatch start = new CountDownLatch(1);
        ConcurrentLinkedQueue<QualityAuxLedger.Result> results = new ConcurrentLinkedQueue<>();
        for (int t = 0; t < 16; t++) {
            QualityAuxLedger l = t % 2 == 0 ? a : b;
            pool.submit(() -> {
                start.await(30, TimeUnit.SECONDS);
                for (int i = 0; i < 25; i++) results.add(l.reserve(QualityAuxAttempt.Kind.JUDGE, "d" + i, bound));
                return null;
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
        long admitted = results.stream().filter(r -> r instanceof QualityAuxLedger.Admitted).count();
        assertThat(results).hasSize(400);
        assertThat(admitted).isEqualTo(50);
        assertThat(results.stream().filter(r -> r instanceof QualityAuxLedger.Refused f && f.reason().equals("call_limit")))
                .hasSize(350);
        // A restart is a new instance over the same row: nothing is reset.
        QualityAuxLedger restarted = replica(50, 1_000_000_000, 0, 256, 1000);
        assertThat(restarted.reserve(QualityAuxAttempt.Kind.AUDIT, "x", bound)).isInstanceOf(QualityAuxLedger.Refused.class);
        assertThat(restarted.snapshot().callsUsed()).isEqualTo(50);
    }

    @Test
    void theSpendCeilingCountsReservedAndUnknownExposure() {
        QualityAuxLedger l = replica(1000, 3000, 10_000, 10, 1000);
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 3; i++) ids.add(((QualityAuxLedger.Admitted) l.reserve(QualityAuxAttempt.Kind.JUDGE, "d", bound)).attemptId());
        assertThat(l.reserve(QualityAuxAttempt.Kind.JUDGE, "d", bound))
                .isEqualTo(new QualityAuxLedger.Refused("spend_limit"));        // 3 x 1000 reserved = the ceiling
        assertThat(l.settle(ids.get(0), 400L, true, null)).isTrue();             // observed: 400 spent, 2000 reserved
        assertThat(l.reserve(QualityAuxAttempt.Kind.JUDGE, "d", bound))                   // 2400 + 1000 > 3000: still refused
                .isEqualTo(new QualityAuxLedger.Refused("spend_limit"));
        assertThat(l.settle(ids.get(1), 0L, true, null)).isTrue();               // 400 spent, 1000 reserved
        assertThat(l.reserve(QualityAuxAttempt.Kind.JUDGE, "d", bound)).isInstanceOf(QualityAuxLedger.Admitted.class);
        var s = l.snapshot();
        assertThat(s.spentMicros()).isEqualTo(400);
        assertThat(s.reservedMicros()).isEqualTo(2000);
    }

    @Test
    void aq38_aTimeoutIsUnknownExposureSettlementIsIdempotentAndReconciliationIsExplicit() {
        QualityAuxLedger l = replica(1000, 1_000_000, 1500, 10, 1000);
        UUID first = ((QualityAuxLedger.Admitted) l.reserve(QualityAuxAttempt.Kind.JUDGE, "d1", bound)).attemptId();
        assertThat(l.settle(first, null, true, "judge_timeout")).isTrue();
        assertThat(l.settle(first, 5L, true, "late duplicate")).isFalse();          // only RESERVED settles
        var s = l.snapshot();
        assertThat(s.unknownMicros()).isEqualTo(1000);                              // kept, not refunded
        assertThat(s.spentMicros()).isZero();
        assertThat(s.inFlight()).isZero();
        UUID second = ((QualityAuxLedger.Admitted) l.reserve(QualityAuxAttempt.Kind.JUDGE, "d2", bound)).attemptId();
        l.settle(second, null, true, "timeout");
        assertThat(l.reserve(QualityAuxAttempt.Kind.JUDGE, "d3", bound))
                .isEqualTo(new QualityAuxLedger.Refused("unknown_exposure_limit"));   // 2000 > 1500: stop
        assertThat(l.reconcile(first, 700, "provider invoice line 42")).isTrue();
        assertThat(l.reconcile(first, 700, "again")).isFalse();
        s = l.snapshot();
        assertThat(s.unknownMicros()).isEqualTo(1000);
        assertThat(s.spentMicros()).isEqualTo(700);
    }

    @Test
    void aProvenUnsentAttemptIsReleasedAndAnExpiredReservationBecomesUnknown() {
        QualityAuxLedger l = replica(1000, 1_000_000, 1_000_000, 10, 1000);
        UUID notSent = ((QualityAuxLedger.Admitted) l.reserve(QualityAuxAttempt.Kind.CLASSIFIER, "d", bound)).attemptId();
        assertThat(l.settle(notSent, null, false, "connect refused")).isTrue();
        assertThat(l.snapshot().reservedMicros()).isZero();
        assertThat(l.snapshot().unknownMicros()).isZero();
        UUID stuck = ((QualityAuxLedger.Admitted) l.reserve(QualityAuxAttempt.Kind.ALTERNATIVE, "d", bound)).attemptId();
        clock.set(clock.get().plusSeconds(120));                                    // past the 60 s deadline
        assertThat(l.expireStale()).isEqualTo(1);
        assertThat(l.snapshot().unknownMicros()).isEqualTo(1000);
        assertThat(jdbc().queryForObject("SELECT state FROM quality_aux_attempts WHERE id = ?", String.class, stuck))
                .isEqualTo("UNKNOWN");
        // AQ44: every attempt is attributable by kind and correlation; no tenant ledger row exists for any of them.
        assertThat(jdbc().queryForObject("SELECT COUNT(*) FROM quality_aux_attempts WHERE correlation = 'd'", Integer.class))
                .isEqualTo(2);
        assertThat(jdbc().queryForObject("SELECT COUNT(*) FROM usage_events", Integer.class)).isZero();
    }

    @Test
    void theConcurrencyBoundHoldsAcrossReplicas() {
        QualityAuxLedger a = replica(1000, 1_000_000, 0, 2, 10);
        QualityAuxLedger b = replica(1000, 1_000_000, 0, 2, 10);
        assertThat(a.reserve(QualityAuxAttempt.Kind.JUDGE, "1", bound)).isInstanceOf(QualityAuxLedger.Admitted.class);
        assertThat(b.reserve(QualityAuxAttempt.Kind.JUDGE, "2", bound)).isInstanceOf(QualityAuxLedger.Admitted.class);
        assertThat(a.reserve(QualityAuxAttempt.Kind.JUDGE, "3", bound)).isEqualTo(new QualityAuxLedger.Refused("concurrency_limit"));
        assertThat(b.reserve(QualityAuxAttempt.Kind.JUDGE, "4", bound)).isEqualTo(new QualityAuxLedger.Refused("concurrency_limit"));
    }

    // ── review 07, R2: atomicity over the RIGHT quantity ─────────────────────────────────────────────────────────

    @Test
    void r2_twoReplicasCannotJointlyAdmitMoreLiabilityThanTheAllowance() throws Exception {
        ceiling = 900;
        QualityAuxLedger a = replica(100, 1000, 100_000, 10, 900);
        QualityAuxLedger b = replica(100, 1000, 100_000, 10, 900);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        ConcurrentLinkedQueue<QualityAuxLedger.Result> results = new ConcurrentLinkedQueue<>();
        for (int t = 0; t < 8; t++) {
            QualityAuxLedger l = t % 2 == 0 ? a : b;
            pool.submit(() -> {
                start.await(30, TimeUnit.SECONDS);
                results.add(l.reserve(QualityAuxAttempt.Kind.CASCADE, "race", 900L));
                return null;
            });
        }
        start.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();
        // each attempt can cost 900 against an allowance of 1000: exactly one may hold liability at a time
        assertThat(results.stream().filter(r -> r instanceof QualityAuxLedger.Admitted)).hasSize(1);
        assertThat(a.snapshot().reservedMicros()).isEqualTo(900);
    }

    @Test
    void r2_theBoundTheCeilingAndTheAllowanceAreIndependent() {
        ceiling = 500;
        QualityAuxLedger l = replica(100, 2000, 100_000, 10, 0);
        assertThat(l.reserve(QualityAuxAttempt.Kind.JUDGE, "a", 501L)).isEqualTo(new QualityAuxLedger.Refused("attempt_over_ceiling"));
        assertThat(l.reserve(QualityAuxAttempt.Kind.JUDGE, "a", (Long) null)).isEqualTo(new QualityAuxLedger.Refused("unbounded"));
        assertThat(l.reserve(QualityAuxAttempt.Kind.JUDGE, "a", 500L)).isInstanceOf(QualityAuxLedger.Admitted.class);
        assertThat(l.reserve(QualityAuxAttempt.Kind.JUDGE, "b", 500L)).isInstanceOf(QualityAuxLedger.Admitted.class);
        assertThat(l.reserve(QualityAuxAttempt.Kind.JUDGE, "c", 500L)).isInstanceOf(QualityAuxLedger.Admitted.class);
        assertThat(l.reserve(QualityAuxAttempt.Kind.JUDGE, "d", 500L)).isInstanceOf(QualityAuxLedger.Admitted.class);
        assertThat(l.reserve(QualityAuxAttempt.Kind.JUDGE, "e", 1L)).isEqualTo(new QualityAuxLedger.Refused("spend_limit"));
        assertThat(l.snapshot().reservedMicros()).isEqualTo(2000);
    }

    @Test
    void r2_aTimeoutKeepsTheAttemptsWholeBoundAsUnknownLiabilityAcrossARestart() {
        ceiling = 900;
        QualityAuxLedger l = replica(100, 100_000, 100_000, 10, 900);
        UUID id = ((QualityAuxLedger.Admitted) l.reserve(QualityAuxAttempt.Kind.CASCADE, "t", 900L)).attemptId();
        assertThat(l.settle(id, null, true, "cascade_timeout")).isTrue();
        QualityAuxLedger restarted = replica(100, 100_000, 100_000, 10, 900);
        assertThat(restarted.snapshot().unknownMicros()).isEqualTo(900);         // the bound, never the old fixed 10
        // an unsettled reservation that outlives a crash becomes unknown at ITS bound too
        UUID stuck = ((QualityAuxLedger.Admitted) restarted.reserve(QualityAuxAttempt.Kind.JUDGE, "s", 700L)).attemptId();
        clock.set(clock.get().plusSeconds(120));
        assertThat(replica(100, 100_000, 100_000, 10, 900).expireStale()).isEqualTo(1);
        assertThat(restarted.snapshot().unknownMicros()).isEqualTo(1600);
        assertThat(jdbc().queryForObject("SELECT state FROM quality_aux_attempts WHERE id = ?", String.class, stuck))
                .isEqualTo("UNKNOWN");
    }

    @Test
    void r2_anObservedOverrunIsSpentNotClippedAndFencesTheAccount() {
        ceiling = 900;
        QualityAuxLedger l = replica(100, 100_000, 100_000, 10, 900);
        UUID id = ((QualityAuxLedger.Admitted) l.reserve(QualityAuxAttempt.Kind.ALTERNATIVE, "o", 100L)).attemptId();
        assertThat(l.settle(id, 350L, true, null)).isTrue();                    // the provider charged more than bounded
        assertThat(l.settle(id, 350L, true, "duplicate")).isFalse();            // idempotent
        var s = l.snapshot();
        assertThat(s.spentMicros()).isEqualTo(350);                            // the real cost is conserved
        assertThat(s.fenced()).isTrue();
        assertThat(s.fenceReason()).contains("above its admitted bound 100");
        assertThat(l.reserve(QualityAuxAttempt.Kind.JUDGE, "next", 10L))
                .isEqualTo(new QualityAuxLedger.Refused("fenced_after_overrun"));   // no further exposure
        assertThat(jdbc().queryForObject("SELECT note FROM quality_aux_attempts WHERE id = ?", String.class, id))
                .startsWith("overrun: actual 350 > admitted bound 100");
        assertThat(l.unfence("ops", "provider price corrected in the registry")).isTrue();
        assertThat(l.reserve(QualityAuxAttempt.Kind.JUDGE, "next", 10L)).isInstanceOf(QualityAuxLedger.Admitted.class);
        assertThat(l.snapshot().spentMicros()).isEqualTo(350);                 // unfencing forgets nothing
    }

    // ── review 10, C2: an overrun discovered at RECONCILIATION fences exactly like one observed at settlement ─────

    @Test
    void c2_aReconciledOverrunIsSpentInFullAndFencesTheAccount() {
        ceiling = 900;
        QualityAuxLedger l = replica(100, 100_000, 100_000, 10, 900);
        UUID id = ((QualityAuxLedger.Admitted) l.reserve(QualityAuxAttempt.Kind.CASCADE, "late", 900L)).attemptId();
        assertThat(l.settle(id, null, true, "cascade_timeout")).isTrue();          // 900 UNKNOWN
        assertThat(l.reconcile(id, 1200, "invoice line 7")).isTrue();
        var s = l.snapshot();
        assertThat(s.spentMicros()).isEqualTo(1200);                               // the whole actual cost
        assertThat(s.unknownMicros()).isZero();                                    // the 900 released once
        assertThat(s.fenced()).isTrue();
        assertThat(s.fenceReason()).contains("above its admitted bound 900");
        assertThat(l.reserve(QualityAuxAttempt.Kind.JUDGE, "next", 10L))
                .isEqualTo(new QualityAuxLedger.Refused("fenced_after_overrun"));
        // restart: the fence is in the row, not in memory
        assertThat(replica(100, 100_000, 100_000, 10, 900).snapshot().fenced()).isTrue();
    }

    @Test
    void c2_aReconciliationAtOrBelowTheBoundDoesNotFence() {
        ceiling = 900;
        QualityAuxLedger l = replica(100, 100_000, 100_000, 10, 900);
        UUID a = ((QualityAuxLedger.Admitted) l.reserve(QualityAuxAttempt.Kind.CASCADE, "eq", 900L)).attemptId();
        UUID b = ((QualityAuxLedger.Admitted) l.reserve(QualityAuxAttempt.Kind.CASCADE, "below", 900L)).attemptId();
        l.settle(a, null, true, "t");
        l.settle(b, null, true, "t");
        assertThat(l.reconcile(a, 900, "exact")).isTrue();
        assertThat(l.reconcile(b, 100, "below")).isTrue();
        assertThat(l.snapshot().fenced()).isFalse();
        assertThat(l.snapshot().spentMicros()).isEqualTo(1000);
    }

    @Test
    void c2_twoReconcilersRacingTheSameOverrunApplyItOnce() throws Exception {
        ceiling = 900;
        QualityAuxLedger a = replica(100, 100_000, 100_000, 10, 900);
        QualityAuxLedger b = replica(100, 100_000, 100_000, 10, 900);
        UUID id = ((QualityAuxLedger.Admitted) a.reserve(QualityAuxAttempt.Kind.CASCADE, "race", 900L)).attemptId();
        a.settle(id, null, true, "timeout");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch go = new CountDownLatch(1);
        var f1 = pool.submit(() -> { go.await(); return a.reconcile(id, 1500, "first"); });
        var f2 = pool.submit(() -> { go.await(); return b.reconcile(id, 1500, "second"); });
        go.countDown();
        assertThat(List.of(f1.get(30, TimeUnit.SECONDS), f2.get(30, TimeUnit.SECONDS))).containsExactlyInAnyOrder(true, false);
        pool.shutdown();
        var s = a.snapshot();
        assertThat(s.spentMicros()).isEqualTo(1500);                               // once, not 3000
        assertThat(s.unknownMicros()).isZero();                                    // released once, never negative
        assertThat(s.fenced()).isTrue();
        assertThat(jdbc().queryForObject("SELECT COUNT(*) FROM quality_aux_attempts WHERE id = ? AND state = 'SETTLED'",
                Integer.class, id)).isEqualTo(1);
    }

    @Test
    void c5_anAdmittedAttemptRecordsThePricingIdentityItWasQuotedAt() {
        ceiling = 900;
        QualityAuxLedger l = replica(100, 100_000, 100_000, 10, 900);
        var quote = new dev.pointsman.gateway.quality.auxiliary.AuxBounds.Quote("gpt-4o-mini", new java.math.BigDecimal("0.00015"),
                new java.math.BigDecimal("0.0006"), 700);
        UUID id = ((QualityAuxLedger.Admitted) l.reserve(QualityAuxAttempt.Kind.JUDGE, "p", quote)).attemptId();
        var row = jdbc().queryForMap("SELECT priced_model, input_per_1k, output_per_1k, reserved_micros FROM "
                + "quality_aux_attempts WHERE id = ?", id);
        assertThat(row.get("priced_model")).isEqualTo("gpt-4o-mini");
        assertThat((java.math.BigDecimal) row.get("input_per_1k")).isEqualByComparingTo("0.00015");
        assertThat((java.math.BigDecimal) row.get("output_per_1k")).isEqualByComparingTo("0.0006");
        assertThat(((Number) row.get("reserved_micros")).longValue()).isEqualTo(700);
    }

    // ── review 13, D1: a quoted admission is ONE transaction ──────────────────────────────────────────────────────

    static dev.pointsman.gateway.quality.auxiliary.AuxBounds.Quote quote(long bound) {
        return new dev.pointsman.gateway.quality.auxiliary.AuxBounds.Quote("gpt-4o-mini", new java.math.BigDecimal("0.00015"),
                new java.math.BigDecimal("0.0006"), bound);
    }

    @Test
    void d1_aFaultBeforeTheQuotedAttemptIsFullyPersistedRollsTheWholeAdmissionBack() {
        ceiling = 900;
        QualityAuxLedger l = replica(100, 100_000, 100_000, 10, 900);
        l.setAdmissionProbe(() -> {
            throw new IllegalStateException("injected: the process dies between the account mutation and the quote");
        });
        QualityAuxLedger.Result r;
        try {
            r = l.reserve(QualityAuxAttempt.Kind.CASCADE, "fault", quote(700));
        } catch (RuntimeException thrown) {
            r = new QualityAuxLedger.Refused("threw: " + thrown.getMessage());
        }
        assertThat(r).isInstanceOf(QualityAuxLedger.Refused.class);              // never Admitted, so never dispatched
        var s = l.snapshot();
        assertThat(s.callsUsed()).isZero();                                       // the account mutation rolled back
        assertThat(s.reservedMicros()).isZero();
        assertThat(s.inFlight()).isZero();
        assertThat(jdbc().queryForObject("SELECT COUNT(*) FROM quality_aux_attempts", Integer.class)).isZero();
    }

    @Test
    void d1_aCommittedQuotedReservationCarriesItsPricingAcrossARestart() {
        ceiling = 900;
        QualityAuxLedger l = replica(100, 100_000, 100_000, 10, 900);
        UUID id = ((QualityAuxLedger.Admitted) l.reserve(QualityAuxAttempt.Kind.JUDGE, "ok", quote(600))).attemptId();
        replica(100, 100_000, 100_000, 10, 900);                                    // a new instance over the same rows
        var row = jdbc().queryForMap("SELECT priced_model, input_per_1k, output_per_1k, reserved_micros, state FROM "
                + "quality_aux_attempts WHERE id = ?", id);
        assertThat(row.get("priced_model")).isEqualTo("gpt-4o-mini");
        assertThat(row.get("input_per_1k")).isNotNull();
        assertThat(row.get("output_per_1k")).isNotNull();
        assertThat(((Number) row.get("reserved_micros")).longValue()).isEqualTo(600);
        assertThat(row.get("state")).isEqualTo("RESERVED");
    }

    @Test
    void d1_aFailureAtCommitIsReportedAsUncertainNeverAsARollback() {
        ceiling = 900;
        replica(100, 100_000, 100_000, 10, 900);                                   // creates the account row
        DriverManagerDataSource ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        // a manager whose commit TAKES EFFECT and then reports failure - the connection dropped on the way back
        DataSourceTransactionManager committingThenFailing = new DataSourceTransactionManager(ds) {
            @Override
            protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus status) {
                super.doCommit(status);
                throw new org.springframework.transaction.TransactionSystemException("connection lost after commit");
            }
        };
        QualityProperties props = new Binder(new MapConfigurationPropertySource(Map.of(
                "pointsman.quality.aux.enabled", "true", "pointsman.quality.aux.account-id", "ops-eval",
                "pointsman.quality.aux.max-calls", "100", "pointsman.quality.aux.max-spend-micros", "100000",
                "pointsman.quality.aux.max-unknown-micros", "100000", "pointsman.quality.aux.max-concurrent", "10",
                "pointsman.quality.aux.max-attempt-micros", "900")))
                .bindOrCreate("pointsman.quality", QualityProperties.class);
        QualityAuxLedger l = new QualityAuxLedger(new JdbcTemplate(ds), new TransactionTemplate(committingThenFailing),
                props, new SimpleMeterRegistry(), clock::get);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> l.reserve(QualityAuxAttempt.Kind.CASCADE, "u", quote(500)))
                .isInstanceOf(QualityAuxLedger.UncertainAdmissionException.class);
        // and it DID commit: the caller has no id, so the reservation stays until it expires to UNKNOWN exposure
        assertThat(jdbc().queryForObject("SELECT COUNT(*) FROM quality_aux_attempts WHERE correlation = 'u'", Integer.class))
                .isEqualTo(1);
        clock.set(clock.get().plusSeconds(120));
        QualityAuxLedger healthy = replica(100, 100_000, 100_000, 10, 900);        // a normal instance, same rows
        assertThat(healthy.expireStale()).isEqualTo(1);
        assertThat(healthy.snapshot().unknownMicros()).isEqualTo(500);
    }
}
