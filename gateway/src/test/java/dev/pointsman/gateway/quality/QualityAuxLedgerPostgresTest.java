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
 * The operator account on REAL Postgres, migrated by the real V57/V58 (AQ37, AQ38, AQ44). Two ledger instances on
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

    QualityAuxLedger replica(long maxCalls, long maxSpend, long maxUnknown, int maxConcurrent, long reservation) {
        DriverManagerDataSource ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        QualityProperties props = new Binder(new MapConfigurationPropertySource(Map.of(
                "pointsman.quality.aux.enabled", "true",
                "pointsman.quality.aux.account-id", "ops-eval",
                "pointsman.quality.aux.max-calls", String.valueOf(maxCalls),
                "pointsman.quality.aux.max-spend-micros", String.valueOf(maxSpend),
                "pointsman.quality.aux.max-unknown-micros", String.valueOf(maxUnknown),
                "pointsman.quality.aux.max-concurrent", String.valueOf(maxConcurrent),
                "pointsman.quality.aux.reservation-micros", String.valueOf(reservation),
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
                for (int i = 0; i < 25; i++) results.add(l.reserve(QualityAuxAttempt.Kind.JUDGE, "d" + i));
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
        assertThat(restarted.reserve(QualityAuxAttempt.Kind.AUDIT, "x")).isInstanceOf(QualityAuxLedger.Refused.class);
        assertThat(restarted.snapshot().callsUsed()).isEqualTo(50);
    }

    @Test
    void theSpendCeilingCountsReservedAndUnknownExposure() {
        QualityAuxLedger l = replica(1000, 3000, 10_000, 10, 1000);
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 3; i++) ids.add(((QualityAuxLedger.Admitted) l.reserve(QualityAuxAttempt.Kind.JUDGE, "d")).attemptId());
        assertThat(l.reserve(QualityAuxAttempt.Kind.JUDGE, "d"))
                .isEqualTo(new QualityAuxLedger.Refused("spend_limit"));        // 3 x 1000 reserved = the ceiling
        assertThat(l.settle(ids.get(0), 400L, true, null)).isTrue();             // observed: 400 spent, 2000 reserved
        assertThat(l.reserve(QualityAuxAttempt.Kind.JUDGE, "d"))                   // 2400 + 1000 > 3000: still refused
                .isEqualTo(new QualityAuxLedger.Refused("spend_limit"));
        assertThat(l.settle(ids.get(1), 0L, true, null)).isTrue();               // 400 spent, 1000 reserved
        assertThat(l.reserve(QualityAuxAttempt.Kind.JUDGE, "d")).isInstanceOf(QualityAuxLedger.Admitted.class);
        var s = l.snapshot();
        assertThat(s.spentMicros()).isEqualTo(400);
        assertThat(s.reservedMicros()).isEqualTo(2000);
    }

    @Test
    void aq38_aTimeoutIsUnknownExposureSettlementIsIdempotentAndReconciliationIsExplicit() {
        QualityAuxLedger l = replica(1000, 1_000_000, 1500, 10, 1000);
        UUID first = ((QualityAuxLedger.Admitted) l.reserve(QualityAuxAttempt.Kind.JUDGE, "d1")).attemptId();
        assertThat(l.settle(first, null, true, "judge_timeout")).isTrue();
        assertThat(l.settle(first, 5L, true, "late duplicate")).isFalse();          // only RESERVED settles
        var s = l.snapshot();
        assertThat(s.unknownMicros()).isEqualTo(1000);                              // kept, not refunded
        assertThat(s.spentMicros()).isZero();
        assertThat(s.inFlight()).isZero();
        UUID second = ((QualityAuxLedger.Admitted) l.reserve(QualityAuxAttempt.Kind.JUDGE, "d2")).attemptId();
        l.settle(second, null, true, "timeout");
        assertThat(l.reserve(QualityAuxAttempt.Kind.JUDGE, "d3"))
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
        UUID notSent = ((QualityAuxLedger.Admitted) l.reserve(QualityAuxAttempt.Kind.CLASSIFIER, "d")).attemptId();
        assertThat(l.settle(notSent, null, false, "connect refused")).isTrue();
        assertThat(l.snapshot().reservedMicros()).isZero();
        assertThat(l.snapshot().unknownMicros()).isZero();
        UUID stuck = ((QualityAuxLedger.Admitted) l.reserve(QualityAuxAttempt.Kind.ALTERNATIVE, "d")).attemptId();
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
        assertThat(a.reserve(QualityAuxAttempt.Kind.JUDGE, "1")).isInstanceOf(QualityAuxLedger.Admitted.class);
        assertThat(b.reserve(QualityAuxAttempt.Kind.JUDGE, "2")).isInstanceOf(QualityAuxLedger.Admitted.class);
        assertThat(a.reserve(QualityAuxAttempt.Kind.JUDGE, "3")).isEqualTo(new QualityAuxLedger.Refused("concurrency_limit"));
        assertThat(b.reserve(QualityAuxAttempt.Kind.JUDGE, "4")).isEqualTo(new QualityAuxLedger.Refused("concurrency_limit"));
    }
}
