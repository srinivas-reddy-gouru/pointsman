package dev.pointsman.gateway.ratelimit;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Slice S3: retention deletes only terminal, unreferenced rows past their period's horizon - never unresolved work. */
@Testcontainers(disabledWithoutDocker = true)
class ManifestRetentionTest {

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    static final Instant NOW = Instant.parse("2026-11-20T12:00:00Z");
    JdbcTemplate jdbc;
    DataSourceTransactionManager txm;
    DriverManagerDataSource ds;
    static boolean migrated;
    ReservationManifest manifest;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void db() {
        ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        jdbc = new JdbcTemplate(ds);
        txm = new DataSourceTransactionManager(ds);
        if (!migrated) {
            org.flywaydb.core.Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
            migrated = true;
        }
        ObjectProvider<JdbcTemplate> j = mock(ObjectProvider.class);
        when(j.getIfAvailable()).thenReturn(jdbc);
        ObjectProvider<org.springframework.transaction.PlatformTransactionManager> t = mock(ObjectProvider.class);
        when(t.getIfAvailable()).thenReturn(txm);
        manifest = new ReservationManifest(true, j, t, new SimpleMeterRegistry(), "/var/lib/pointsman/journal", 35, false, 3_600_000L);
        jdbc.update("delete from usage_charges");
        jdbc.update("delete from counter_reservation");
    }

    @SuppressWarnings("unchecked")
    private ManifestRetention retention(int batchSize) {
        ObjectProvider<JdbcTemplate> j = mock(ObjectProvider.class);
        when(j.getIfAvailable()).thenReturn(jdbc);
        ObjectProvider<org.springframework.transaction.PlatformTransactionManager> t = mock(ObjectProvider.class);
        when(t.getIfAvailable()).thenReturn(txm);
        return new ManifestRetention(manifest, j, t, new SimpleMeterRegistry(), 35, batchSize);
    }

    /** One row with a charge when settled; periodEnd relative to NOW. */
    private UUID row(String state, String applyState, Instant periodEnd, boolean charge) {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into counter_reservation (counter_reservation_id, request_id, instance_id, generation, counter_key, rule_id,"
                + " bucket_id, period_start, period_end, reserved_micros, upper_bound_micros, state, apply_state, settled_micros)"
                + " values (?, ?, 'gw', 1, '{t1}:limitrule:k:p', ?, 'p', ?, ?, 1000000, 1000000, ?, ?, ?)",
                id, UUID.randomUUID(), UUID.randomUUID(), Timestamp.from(periodEnd.minusSeconds(3600)), Timestamp.from(periodEnd),
                state, applyState, "SETTLED".equals(state) ? 35L : null);
        if (charge) {
            jdbc.update("insert into usage_charges (event_id, counter_reservation_id, counter_key, rule_id, bucket_id, micros, generation, evidence_seq)"
                    + " values (?, ?, '{t1}:limitrule:k:p', ?, 'p', 35, 1, nextval('evidence_seq_seq'))", UUID.randomUUID(), id, UUID.randomUUID());
        }
        return id;
    }

    private boolean exists(UUID id) {
        return jdbc.queryForObject("select count(*) from counter_reservation where counter_reservation_id = ?", Long.class, id) > 0;
    }

    private long charges(UUID id) {
        return jdbc.queryForObject("select count(*) from usage_charges where counter_reservation_id = ?", Long.class, id);
    }

    @Test
    void terminalRowsPastTheirPeriodsHorizonLeaveWithTheirChargesAndNothingElseDoes() {
        Instant old = NOW.minusSeconds(36L * 86_400);   // period ended 36 days ago: past the 35-day horizon
        UUID applied = row("SETTLED", "LEGACY_APPLIED", old, true);
        UUID none = row("SETTLED", "LEGACY_NONE", old, true);
        UUID refused = row("REFUSED", null, old, false);
        UUID released = row("RELEASED", null, old, false);
        // Unresolved work, all past the horizon: kept whatever their age.
        UUID unknown = row("SETTLED", "LEGACY_UNKNOWN", old, true);
        UUID notApplied = row("SETTLED", "LEGACY_NOT_APPLIED", old, true);
        UUID fenced = row("SETTLED", "LEGACY_FENCED", old, true);
        UUID owed = row("SETTLED", "OWED", old, true);
        UUID preserved = row("SETTLED", "PRESERVED", old, true);
        UUID admitted = row("ADMITTED", null, old, false);
        UUID prepared = row("PREPARED", null, old, false);
        UUID unknownState = row("UNKNOWN", null, old, false);
        UUID unheardOf = row("SETTLED", "SOMETHING_NEW", old, true);

        ManifestRetention.Report report = retention(1000).purge(NOW);

        assertThat(report.reservations()).isEqualTo(4);
        assertThat(report.charges()).isEqualTo(2);
        for (UUID gone : List.of(applied, none, refused, released)) assertThat(exists(gone)).as("eligible: " + gone).isFalse();
        assertThat(charges(applied)).isZero();
        for (UUID kept : List.of(unknown, notApplied, fenced, owed, preserved, admitted, prepared, unknownState, unheardOf)) {
            assertThat(exists(kept)).as("unresolved, kept: " + kept).isTrue();
        }
        assertThat(charges(unknown)).as("the charge is the evidence a recovery re-derives from").isEqualTo(1);
        assertThat(report.unresolvedPastHorizon()).isEqualTo(9);
    }

    /** v1 qualification Q02.13 (24 September 2026): in the transaction-first mode the v1 profile runs, a settled row whose
     *  owed adjustment is DONE (APPLIED, VOID) is terminal and leaves on the same horizon with its charge; unfinished work
     *  (OWED, APPLYING, PRESERVED) never does. Before, finished rows of this mode were kept forever and counted unresolved. */
    @Test
    void transactionFirstTerminalRowsLeaveAndUnfinishedWorkStays() {
        Instant old = NOW.minusSeconds(36L * 86_400);
        UUID applied = row("SETTLED", "APPLIED", old, true);
        UUID voided = row("SETTLED", "VOID", old, true);
        UUID owed = row("SETTLED", "OWED", old, true);
        UUID applying = row("SETTLED", "APPLYING", old, true);
        UUID preserved = row("SETTLED", "PRESERVED", old, true);
        UUID recent = row("SETTLED", "APPLIED", NOW.minusSeconds(34L * 86_400), true);

        ManifestRetention.Report report = retention(1000).purge(NOW);

        assertThat(report.reservations()).isEqualTo(2);
        assertThat(report.charges()).isEqualTo(2);
        for (UUID gone : List.of(applied, voided)) {
            assertThat(exists(gone)).as("terminal: " + gone).isFalse();
            assertThat(charges(gone)).isZero();
        }
        for (UUID kept : List.of(owed, applying, preserved)) assertThat(exists(kept)).as("unfinished: " + kept).isTrue();
        assertThat(exists(recent)).as("inside the horizon").isTrue();
        assertThat(report.unresolvedPastHorizon()).isEqualTo(3);
    }

    /** v1 qualification gate 2 (25 September 2026): a RELEASED row is the release's intent until its outcome is known. */
    @Test
    void aReleaseWhoseStoreOutcomeIsPendingOrUnresolvedStays() {
        Instant old = NOW.minusSeconds(40L * 86_400);
        UUID released = row("RELEASED", null, old, false);
        jdbc.update("update counter_reservation set apply_status = 'released' where counter_reservation_id = ?", released);
        UUID pending = row("RELEASED", null, old, false);
        jdbc.update("update counter_reservation set apply_status = 'release_pending' where counter_reservation_id = ?", pending);
        UUID unresolved = row("RELEASED", null, old, false);
        jdbc.update("update counter_reservation set apply_status = 'reserve_unresolved:marker_expired' where counter_reservation_id = ?", unresolved);

        retention(1000).purge(NOW);

        assertThat(exists(released)).as("released and confirmed: terminal").isFalse();
        assertThat(exists(pending)).as("the hold may still be on the counter").isTrue();
        assertThat(exists(unresolved)).as("left for the operator").isTrue();
    }

    @Test
    void theHorizonIsThePeriodEndPlusTheRetentionNotTheSettlementTime() {
        Instant justInside = NOW.minusSeconds(35L * 86_400).plusSeconds(60);   // period ended 35 days ago less a minute
        Instant justPast = NOW.minusSeconds(35L * 86_400).minusSeconds(60);
        UUID inside = row("SETTLED", "LEGACY_APPLIED", justInside, true);
        UUID past = row("SETTLED", "LEGACY_APPLIED", justPast, true);
        retention(1000).purge(NOW);
        assertThat(exists(inside)).isTrue();
        assertThat(exists(past)).isFalse();
    }

    @Test
    void batchesAreBoundedAndTheLoopRunsUntilThePredicateIsEmpty() {
        Instant old = NOW.minusSeconds(40L * 86_400);
        for (int i = 0; i < 7; i++) row("RELEASED", null, old, false);
        ManifestRetention.Report report = retention(3).purge(NOW);
        assertThat(report.reservations()).isEqualTo(7);
        assertThat(jdbc.queryForObject("select count(*) from counter_reservation where state = 'RELEASED'", Long.class)).isZero();
    }

    @Test
    void aRowLockedByASettlementInFlightIsSkippedNotWaitedForAndGoesNextTime() throws Exception {
        Instant old = NOW.minusSeconds(40L * 86_400);
        UUID locked = row("SETTLED", "LEGACY_APPLIED", old, true);
        UUID free = row("SETTLED", "LEGACY_APPLIED", old, true);
        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread settlement = new Thread(() -> {
            try (java.sql.Connection c = ds.getConnection()) {
                c.setAutoCommit(false);
                try (java.sql.PreparedStatement ps = c.prepareStatement("select state from counter_reservation where counter_reservation_id = ? for update")) {
                    ps.setObject(1, locked);
                    ps.executeQuery();
                }
                held.countDown();
                release.await();
                c.rollback();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }, "settlement-holding-the-row");
        settlement.start();
        assertThat(held.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        long t = System.nanoTime();
        ManifestRetention.Report first = retention(1000).purge(NOW);
        assertThat(System.nanoTime() - t).as("skip locked: no wait on the settlement").isLessThan(5_000_000_000L);
        assertThat(first.reservations()).isEqualTo(1);
        assertThat(exists(locked)).isTrue();
        assertThat(exists(free)).isFalse();
        release.countDown();
        settlement.join(10_000);
        assertThat(retention(1000).purge(NOW).reservations()).isEqualTo(1);
        assertThat(exists(locked)).isFalse();
    }

    @Test
    void aZeroBatchOrRetentionIsRefusedAtConstruction() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> retentionWith(0, 35)).isInstanceOf(IllegalStateException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> retentionWith(10, 0)).isInstanceOf(IllegalStateException.class);
    }

    @SuppressWarnings("unchecked")
    private ManifestRetention retentionWith(int batchSize, int days) {
        ObjectProvider<JdbcTemplate> j = mock(ObjectProvider.class);
        ObjectProvider<org.springframework.transaction.PlatformTransactionManager> t = mock(ObjectProvider.class);
        return new ManifestRetention(manifest, j, t, new SimpleMeterRegistry(), days, batchSize);
    }
}
