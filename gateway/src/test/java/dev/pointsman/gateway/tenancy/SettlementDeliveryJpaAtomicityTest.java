package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.ratelimit.ReservationManifest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Slice S3: the settlement's delivery transaction writes the ledger row through the REAL JPA repository and the
 * charges and reservation state through JDBC, under the APPLICATION's transaction manager (Spring Data JPA's
 * JpaTransactionManager) on a real PostgreSQL with the migrations applied. The component test in the ratelimit
 * package proves the JDBC half under a DataSourceTransactionManager; this proves the two halves commit and roll
 * back TOGETHER where it matters - a rolled-back delivery leaves neither a row nor a charge, an unacknowledged
 * commit replays to the same rows once.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
@Transactional(propagation = Propagation.NOT_SUPPORTED)   // the delivery manages its own transactions; none wraps the test
class SettlementDeliveryJpaAtomicityTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "none");   // the migrations own the schema
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.type.preferred_instant_jdbc_type", () -> "TIMESTAMP_WITH_TIMEZONE");
        registry.add("spring.flyway.enabled", () -> "true");
        registry.add("spring.flyway.locations", () -> "classpath:db/migration");
    }

    @Autowired UsageEventRepository ledger;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txm;
    ReservationManifest manifest;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void manifest() {
        assertThat(txm).as("the application's manager: JPA, so the row and the JDBC writes share one transaction")
                .isInstanceOf(JpaTransactionManager.class);
        ObjectProvider<JdbcTemplate> j = mock(ObjectProvider.class);
        when(j.getIfAvailable()).thenReturn(jdbc);
        ObjectProvider<PlatformTransactionManager> t = mock(ObjectProvider.class);
        when(t.getIfAvailable()).thenReturn(txm);
        manifest = new ReservationManifest(true, j, t, new SimpleMeterRegistry(), "/var/lib/pointsman/journal", 35, false, 3_600_000L);
        jdbc.update("insert into budget_trust (tag, generation, state, max_durable_seq, recovery_id, trusted_at)"
                + " values ('t1', 3, 'TRUSTED', 0, null, now()) on conflict (tag) do nothing");
    }

    private List<UUID> admitted(long reservedMicros) {
        List<ReservationManifest.Entry> entries = List.of(
                new ReservationManifest.Entry(UUID.randomUUID(), "{t1}:limitrule:a:2026-09", UUID.randomUUID(), "2026-09",
                        java.time.Instant.parse("2026-09-01T00:00:00Z"), java.time.Instant.parse("2026-10-01T00:00:00Z"), reservedMicros, reservedMicros, 3),
                new ReservationManifest.Entry(UUID.randomUUID(), "{t1}:limitrule:b:2026-09", UUID.randomUUID(), "2026-09",
                        java.time.Instant.parse("2026-09-01T00:00:00Z"), java.time.Instant.parse("2026-10-01T00:00:00Z"), reservedMicros, reservedMicros, 3));
        List<UUID> ids = manifest.prepare(UUID.randomUUID(), "t1", entries);
        manifest.transition(ids, ReservationManifest.Transition.ADMITTED, 3);
        return ids;
    }

    private UsageEvent record(UUID request, List<UUID> ids, BigDecimal cost) {
        SettlementReservation s = SettlementTestEvents.reservation("t1", 3,
                SettlementTestEvents.counter(ids.get(0), "{t1}:limitrule:a:2026-09", "2026-09", 1_000_000, 3, "APPLIED"),
                SettlementTestEvents.counter(ids.get(1), "{t1}:limitrule:b:2026-09", "2026-09", 1_000_000, 3, "APPLIED"));
        return SettlementTestEvents.settling(request, cost, 75, s);
    }

    @Test
    void theRowTheChargesAndTheStateCommitTogether() {
        List<UUID> ids = admitted(1_000_000);
        UUID request = UUID.randomUUID();
        assertThat(manifest.deliver(record(request, ids, new BigDecimal("0.000035")), ledger)).isEqualTo(SettlementDelivery.Result.SETTLED);
        assertThat(jdbc.queryForObject("select count(*) from usage_events where event_id = ?", Long.class, request)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from usage_charges where event_id = ? and micros = 35", Long.class, request)).isEqualTo(2);
        assertThat(jdbc.queryForList("select apply_state from counter_reservation where request_id in"
                + " (select request_id from counter_reservation where counter_reservation_id = ?)", String.class, ids.get(0)))
                .containsOnly("LEGACY_APPLIED");
        assertThat(jdbc.queryForObject("select count(*) from counter_reservation where counter_reservation_id in (?, ?) and state = 'SETTLED'"
                + " and settled_micros = 35 and evidence_seq is not null", Long.class, ids.get(0), ids.get(1))).isEqualTo(2);
    }

    @Test
    void aRolledBackDeliveryLeavesNeitherTheRowNorAChargeNorAnyState() {
        List<UUID> ids = admitted(1_000_000);
        UUID request = UUID.randomUUID();
        // The JDBC half fails AFTER the JPA row was flushed inside the same transaction: the row must roll back with it.
        jdbc.execute("alter table counter_reservation add constraint jpa_no_settle check (state <> 'SETTLED') not valid");
        try {
            assertThatThrownBy(() -> manifest.deliver(record(request, ids, new BigDecimal("0.000035")), ledger))
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
        } finally {
            jdbc.execute("alter table counter_reservation drop constraint jpa_no_settle");
        }
        assertThat(jdbc.queryForObject("select count(*) from usage_events where event_id = ?", Long.class, request))
                .as("the JPA row rolled back with the JDBC failure").isZero();
        assertThat(ledger.existsByEventId(request)).isFalse();
        assertThat(jdbc.queryForObject("select count(*) from usage_charges where event_id = ?", Long.class, request)).isZero();
        assertThat(jdbc.queryForList("select state from counter_reservation where counter_reservation_id in (?, ?)", String.class, ids.get(0), ids.get(1)))
                .containsOnly("ADMITTED");
        assertThat(jdbc.queryForList("select apply_state from counter_reservation where counter_reservation_id in (?, ?)", String.class, ids.get(0), ids.get(1)))
                .containsOnlyNulls();
    }

    @Test
    void aReplayAfterALostAcknowledgementLandsTheSameRowsOnce() {
        List<UUID> ids = admitted(1_000_000);
        UUID request = UUID.randomUUID();
        UsageEvent first = record(request, ids, new BigDecimal("0.000035"));
        assertThat(manifest.deliver(first, ledger)).isEqualTo(SettlementDelivery.Result.SETTLED);
        // The record replays as a fresh object (read back from the journal), the same event id and amounts.
        assertThat(manifest.deliver(record(request, ids, new BigDecimal("0.000035")), ledger)).isEqualTo(SettlementDelivery.Result.ALREADY_SETTLED);
        assertThat(jdbc.queryForObject("select count(*) from usage_events where event_id = ?", Long.class, request)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from usage_charges where event_id = ?", Long.class, request)).isEqualTo(2);
    }

    @Test
    void aRecordThatDisagreesWithTheCommittedRowIsRefusedAndNothingChanges() {
        List<UUID> ids = admitted(1_000_000);
        UUID request = UUID.randomUUID();
        manifest.deliver(record(request, ids, new BigDecimal("0.000035")), ledger);
        assertThatThrownBy(() -> manifest.deliver(record(request, ids, new BigDecimal("0.000036")), ledger))
                .isInstanceOf(SettlementDelivery.SettlementConflictException.class);
        assertThat(jdbc.queryForObject("select cost_usd from usage_events where event_id = ?", BigDecimal.class, request))
                .isEqualByComparingTo("0.000035");
        assertThat(jdbc.queryForObject("select count(*) from usage_charges where event_id = ? and micros = 35", Long.class, request)).isEqualTo(2);
    }
}
