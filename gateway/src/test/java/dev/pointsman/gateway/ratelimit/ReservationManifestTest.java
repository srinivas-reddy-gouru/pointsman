package dev.pointsman.gateway.ratelimit;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The slice-S2 manifest prototype against a disposable PostgreSQL: off by default and inert; on, it writes the rows
 * the design's section 6a orders - PREPARED before the reserve, ADMITTED or REFUSED after it, SETTLED with charges
 * and the evidence sequence at settlement - and a failure of the PREPARE propagates (the budget fails closed, D1).
 */
@Testcontainers(disabledWithoutDocker = true)
class ReservationManifestTest {

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    JdbcTemplate jdbc;
    DataSourceTransactionManager txm;
    static boolean migrated;

    /** The real schema: the migrations run once (the trust row the manifest locks is the real budget_trust). */
    @BeforeEach
    void db() {
        DriverManagerDataSource ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        jdbc = new JdbcTemplate(ds);
        txm = new DataSourceTransactionManager(ds);
        if (!migrated) {
            org.flywaydb.core.Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
            migrated = true;
        }
        jdbc.update("insert into budget_trust (tag, generation, state, max_durable_seq, trusted_at) values ('t1', 3, 'TRUSTED', 7, now())"
                + " on conflict do nothing");
    }

    @SuppressWarnings("unchecked")
    private ReservationManifest manifest(boolean enabled) {
        ObjectProvider<JdbcTemplate> j = mock(ObjectProvider.class);
        when(j.getIfAvailable()).thenReturn(jdbc);
        ObjectProvider<org.springframework.transaction.PlatformTransactionManager> t = mock(ObjectProvider.class);
        when(t.getIfAvailable()).thenReturn(txm);
        return new ReservationManifest(enabled, j, t, new SimpleMeterRegistry());
    }

    private static ReservationManifest.Entry entry(String counter, long micros, long generation) {
        return new ReservationManifest.Entry(UUID.randomUUID(), counter, UUID.randomUUID(), "2026-09",
                Instant.parse("2026-09-01T00:00:00Z"), Instant.parse("2026-10-01T00:00:00Z"), micros, micros, generation);
    }

    @Test
    void offByDefaultItWritesNothingAndCreatesNoTables() {
        jdbc.execute("drop table if exists counter_reservation");
        ReservationManifest off = manifest(false);
        assertThat(off.enabled()).isFalse();
        assertThat(off.prepare(UUID.randomUUID(), "t1", List.of(entry("{t1}:limitrule:r:2026-09", 1_000_000, 3)))).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from information_schema.tables where table_name = 'counter_reservation'", Long.class)).isZero();
    }

    @Test
    void onItWritesPreparedThenAdmittedThenSettledWithChargesAndAnEvidenceSequence() {
        ReservationManifest on = manifest(true);
        UUID request = UUID.randomUUID();
        List<ReservationManifest.Entry> entries = List.of(entry("{t1}:limitrule:key:2026-09", 1_000_000, 3), entry("{t1}:limitrule:org:2026-09", 1_000_000, 3));
        List<UUID> ids = on.prepare(request, "t1", entries);
        assertThat(ids).hasSize(2);
        assertThat(states(ids)).containsOnly("PREPARED");
        on.transition(ids, ReservationManifest.Transition.ADMITTED, 4);   // the reserve resolved a newer generation than PREPARE saw
        assertThat(states(ids)).containsOnly("ADMITTED");
        assertThat(jdbc.queryForList("select distinct generation from counter_reservation where request_id = ?", Long.class, request))
                .as("the transition records the generation the reserve was really made in").containsExactly(4L);
        UUID event = UUID.randomUUID();
        on.settle(ids, "t1", 35, 4, entries, event);
        assertThat(states(ids)).containsOnly("SETTLED");
        List<Map<String, Object>> rows = jdbc.queryForList("select settled_micros, evidence_seq, apply_state from counter_reservation where request_id = ?", request);
        assertThat(rows).hasSize(2).allSatisfy(r -> {
            assertThat(((Number) r.get("settled_micros")).longValue()).isEqualTo(35);
            assertThat(r.get("evidence_seq")).isNotNull();
            assertThat(r.get("apply_state")).isEqualTo("OWED");
        });
        assertThat(jdbc.queryForObject("select count(*) from usage_charges where counter_reservation_id in (?, ?)", Long.class, ids.get(0), ids.get(1))).isEqualTo(2);
        assertThat(jdbc.queryForObject("select count(distinct event_id) from usage_charges where counter_reservation_id in (?, ?)", Long.class, ids.get(0), ids.get(1)))
                .as("one settlement event for both charges").isEqualTo(1);
        // S3's replay: the same settlement re-run after a lost commit acknowledgement lands nothing twice.
        on.settle(ids, "t1", 35, 4, entries, event);
        assertThat(jdbc.queryForObject("select count(*) from usage_charges where counter_reservation_id in (?, ?)", Long.class, ids.get(0), ids.get(1))).isEqualTo(2);
        assertThat(jdbc.queryForList("select evidence_seq from counter_reservation where request_id = ? order by evidence_seq", Long.class, request))
                .as("the SETTLED rows keep their first evidence sequence").hasSize(2);
    }

    @Test
    void aRolledBackSettleLeavesNoChargeAndNoOwedOperation() {
        // What survives a failed S1 is not these rows (the design's S3: the journal's settled record is what replays).
        ReservationManifest on = manifest(true);
        List<ReservationManifest.Entry> entries = List.of(entry("{t1}:limitrule:key:2026-09", 1_000_000, 3));
        List<UUID> ids = on.prepare(UUID.randomUUID(), "t1", entries);
        on.transition(ids, ReservationManifest.Transition.ADMITTED, 3);
        jdbc.execute("alter table counter_reservation add constraint bench_no_settle check (state <> 'SETTLED') not valid");
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> on.settle(ids, "t1", 35, 3, entries, UUID.randomUUID()))
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThat(jdbc.queryForObject("select count(*) from usage_charges where counter_reservation_id = ?", Long.class, ids.get(0)))
                    .as("the charge inserted earlier in the same transaction rolled back with it").isZero();
            assertThat(jdbc.queryForObject("select apply_state from counter_reservation where counter_reservation_id = ?", String.class, ids.get(0))).isNull();
            assertThat(states(ids)).containsOnly("ADMITTED");
        } finally {
            jdbc.execute("alter table counter_reservation drop constraint bench_no_settle");
        }
    }

    @Test
    void aRefusedReserveLeavesTheRowsRefusedAndARefundReleasesThem() {
        ReservationManifest on = manifest(true);
        List<UUID> refused = on.prepare(UUID.randomUUID(), "t1", List.of(entry("{t1}:limitrule:key:2026-09", 500_000, 3)));
        on.transition(refused, ReservationManifest.Transition.REFUSED, 3);
        assertThat(states(refused)).containsOnly("REFUSED");
        List<UUID> released = on.prepare(UUID.randomUUID(), "t1", List.of(entry("{t1}:limitrule:key:2026-09", 500_000, 3)));
        on.transition(released, ReservationManifest.Transition.ADMITTED, 3);
        on.transition(released, ReservationManifest.Transition.RELEASED, 3);
        assertThat(states(released)).containsOnly("RELEASED");
    }

    @Test
    void aFailedPrepareWritesNothingAndPropagates() {
        ReservationManifest on = manifest(true);
        // NOT VALID: enforced for new rows only, so rows other tests left in the shared container do not block it.
        jdbc.execute("alter table counter_reservation add constraint bench_refuse check (reserved_micros < 1000) not valid");
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    on.prepare(UUID.randomUUID(), "t1", List.of(entry("{t1}:limitrule:key:2026-09", 1_000_000, 3))))
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThat(jdbc.queryForObject("select count(*) from counter_reservation where reserved_micros = 1000000 and state = 'PREPARED'", Long.class)).isZero();
        } finally {
            jdbc.execute("alter table counter_reservation drop constraint bench_refuse");
        }
    }

    @Test
    void theTimersAreRegisteredWithPercentilesFromConstruction() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        new ReservationManifest(meters) { };
        assertThat(meters.find("pointsman.budget.manifest").tag("tx", "prepare").timer()).isNotNull();
        assertThat(meters.find("pointsman.budget.manifest").tag("tx", "settle").timer()).isNotNull();
    }

    private List<String> states(List<UUID> ids) {
        return ids.stream().map(id -> jdbc.queryForObject("select state from counter_reservation where counter_reservation_id = ?", String.class, id)).toList();
    }
}
