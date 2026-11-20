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
        return new ReservationManifest(enabled, j, t, new SimpleMeterRegistry(), "/var/lib/pointsman/journal", 35, false, 3_600_000L);
    }

    /** The ledger as the delivery sees it, over THIS test's DataSourceTransactionManager: a repository double whose
     *  reads and writes go through the transaction's own connection, so a rollback takes the row with it. */
    private dev.pointsman.gateway.tenancy.UsageEventRepository ledger() {
        dev.pointsman.gateway.tenancy.UsageEventRepository ledger = mock(dev.pointsman.gateway.tenancy.UsageEventRepository.class);
        when(ledger.existsByEventId(org.mockito.ArgumentMatchers.any())).thenAnswer(inv ->
                jdbc.queryForObject("select count(*) from usage_events where event_id = ?", Long.class, (UUID) inv.getArgument(0)) > 0);
        when(ledger.saveAndFlush(org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> {
            dev.pointsman.gateway.tenancy.UsageEvent e = inv.getArgument(0);
            jdbc.update("insert into usage_events (org_id, api_key_id, model, provider, prompt_tokens, completion_tokens, total_tokens,"
                    + " cost_usd, cache_hit, status, origin, usage_provenance, event_id, request_id, created_at)"
                    + " values (?, ?, 'model', 'provider', 0, 0, ?, ?, false, 200, 'UPSTREAM', 'OBSERVED', ?, ?, now())",
                    UUID.randomUUID(), UUID.randomUUID(), e.getTotalTokens(), e.getCostUsd(), e.getEventId(), e.getRequestId());
            return e;
        });
        return ledger;
    }

    private static dev.pointsman.gateway.tenancy.UsageEvent record(UUID request, List<UUID> ids, List<ReservationManifest.Entry> entries,
                                                                  String cost, long generation, String... legacy) {
        dev.pointsman.gateway.tenancy.SettlementReservation.Counter[] counters = new dev.pointsman.gateway.tenancy.SettlementReservation.Counter[ids.size()];
        for (int i = 0; i < ids.size(); i++) {
            counters[i] = dev.pointsman.gateway.tenancy.SettlementTestEvents.counter(ids.get(i), entries.get(i).counterKey(),
                    entries.get(i).bucketId(), entries.get(i).reservedMicros(), generation, i < legacy.length ? legacy[i] : "APPLIED");
        }
        return dev.pointsman.gateway.tenancy.SettlementTestEvents.settling(request, new java.math.BigDecimal(cost), 75,
                dev.pointsman.gateway.tenancy.SettlementTestEvents.reservation("t1", generation, counters));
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
        // S3: the delivery transaction from the journaled record - the row, the charges and SETTLED, one transaction,
        // the event id being the request id, the apply state naming what the legacy adjustment did (never OWED).
        dev.pointsman.gateway.tenancy.UsageEventRepository ledger = ledger();
        assertThat(on.deliver(record(request, ids, entries, "0.000035", 4, "APPLIED", "FENCED"), ledger))
                .isEqualTo(dev.pointsman.gateway.tenancy.SettlementDelivery.Result.SETTLED);
        assertThat(states(ids)).containsOnly("SETTLED");
        assertThat(jdbc.queryForObject("select count(*) from usage_events where event_id = ?", Long.class, request)).isEqualTo(1);
        List<Map<String, Object>> rows = jdbc.queryForList("select settled_micros, evidence_seq, apply_state from counter_reservation where request_id = ? order by apply_state", request);
        assertThat(rows).hasSize(2).allSatisfy(r -> {
            assertThat(((Number) r.get("settled_micros")).longValue()).isEqualTo(35);
            assertThat(r.get("evidence_seq")).isNotNull();
        });
        assertThat(rows.stream().map(r -> r.get("apply_state")).toList()).containsExactly("LEGACY_APPLIED", "LEGACY_FENCED");
        assertThat(jdbc.queryForObject("select count(*) from usage_charges where event_id = ? and micros = 35 and generation = 4", Long.class, request)).isEqualTo(2);
        assertThat(jdbc.queryForObject("select count(distinct event_id) from usage_charges where counter_reservation_id in (?, ?)", Long.class, ids.get(0), ids.get(1)))
                .as("one settlement event for both charges, and it is the request id").isEqualTo(1);
        // The replay after a lost commit acknowledgement: the same record, read back fresh, lands nothing twice.
        assertThat(on.deliver(record(request, ids, entries, "0.000035", 4, "APPLIED", "FENCED"), ledger))
                .isEqualTo(dev.pointsman.gateway.tenancy.SettlementDelivery.Result.ALREADY_SETTLED);
        assertThat(jdbc.queryForObject("select count(*) from usage_charges where counter_reservation_id in (?, ?)", Long.class, ids.get(0), ids.get(1))).isEqualTo(2);
        assertThat(jdbc.queryForObject("select count(*) from usage_events where event_id = ?", Long.class, request)).isEqualTo(1);
        assertThat(jdbc.queryForList("select evidence_seq from counter_reservation where request_id = ? order by evidence_seq", Long.class, request))
                .as("the SETTLED rows keep their first evidence sequence").hasSize(2);
    }

    @Test
    void aRecordThatDisagreesWithWhatIsCommittedIsRefusedWithoutOverwritingAnything() {
        ReservationManifest on = manifest(true);
        UUID request = UUID.randomUUID();
        List<ReservationManifest.Entry> entries = List.of(entry("{t1}:limitrule:key:2026-09", 1_000_000, 3));
        List<UUID> ids = on.prepare(request, "t1", entries);
        on.transition(ids, ReservationManifest.Transition.ADMITTED, 3);
        dev.pointsman.gateway.tenancy.UsageEventRepository ledger = ledger();
        on.deliver(record(request, ids, entries, "0.000035", 3), ledger);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> on.deliver(record(request, ids, entries, "0.000099", 3), ledger))
                .isInstanceOf(dev.pointsman.gateway.tenancy.SettlementDelivery.SettlementConflictException.class);
        assertThat(jdbc.queryForObject("select micros from usage_charges where event_id = ? and counter_reservation_id = ?", Long.class, request, ids.get(0))).isEqualTo(35);
        assertThat(jdbc.queryForObject("select settled_micros from counter_reservation where counter_reservation_id = ?", Long.class, ids.get(0))).isEqualTo(35);
        assertThat(jdbc.queryForObject("select cost_usd from usage_events where event_id = ?", java.math.BigDecimal.class, request)).isEqualByComparingTo("0.000035");
    }

    @Test
    void aReservationThatIsNotAdmittedCannotBeSettledByARecord() {
        ReservationManifest on = manifest(true);
        UUID request = UUID.randomUUID();
        List<ReservationManifest.Entry> entries = List.of(entry("{t1}:limitrule:key:2026-09", 1_000_000, 3));
        List<UUID> ids = on.prepare(request, "t1", entries);
        on.transition(ids, ReservationManifest.Transition.REFUSED, 3);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> on.deliver(record(request, ids, entries, "0.000035", 3), ledger()))
                .isInstanceOf(dev.pointsman.gateway.tenancy.SettlementDelivery.SettlementConflictException.class)
                .hasMessageContaining("REFUSED");
        assertThat(jdbc.queryForObject("select count(*) from usage_events where event_id = ?", Long.class, request)).as("the row rolled back with the refusal").isZero();
        assertThat(states(ids)).containsOnly("REFUSED");
    }

    private static dev.pointsman.gateway.tenancy.UsageEvent recordWithPeriodEnd(UUID request, List<UUID> ids, List<ReservationManifest.Entry> entries, long periodEndMs) {
        dev.pointsman.gateway.tenancy.SettlementReservation.Counter[] counters = new dev.pointsman.gateway.tenancy.SettlementReservation.Counter[ids.size()];
        for (int i = 0; i < ids.size(); i++) {
            counters[i] = dev.pointsman.gateway.tenancy.SettlementTestEvents.counter(ids.get(i), entries.get(i).counterKey(),
                    entries.get(i).bucketId(), entries.get(i).reservedMicros(), 3, "APPLIED", periodEndMs);
        }
        return dev.pointsman.gateway.tenancy.SettlementTestEvents.settling(request, new java.math.BigDecimal("0.000035"), 75,
                dev.pointsman.gateway.tenancy.SettlementTestEvents.reservation("t1", 3, counters));
    }

    @Test
    void rowsGoneForAPeriodPastTheRetentionHorizonIsProvenRetirementTheRowLandsAndTheRecordIsDone() {
        ReservationManifest on = manifest(true);
        UUID request = UUID.randomUUID();
        List<ReservationManifest.Entry> entries = List.of(entry("{t1}:limitrule:key:2026-09", 1_000_000, 3));
        List<UUID> ids = on.prepare(request, "t1", entries);
        jdbc.update("delete from counter_reservation where counter_reservation_id = ?", ids.get(0));
        long fortyDaysAgo = System.currentTimeMillis() - 40L * 86_400_000L;
        assertThat(on.deliver(recordWithPeriodEnd(request, ids, entries, fortyDaysAgo), ledger()))
                .isEqualTo(dev.pointsman.gateway.tenancy.SettlementDelivery.Result.RETIRED);
        assertThat(jdbc.queryForObject("select count(*) from usage_events where event_id = ?", Long.class, request)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from usage_charges where event_id = ?", Long.class, request)).isZero();
    }

    @Test
    void rowsGoneForACurrentPeriodIsUnexplainedAbsenceTheRowLandsAndTheRecordIsHeldAsEvidence() {
        // A database restored to before PREPARE: the record is the only evidence of those counters; never acknowledged.
        ReservationManifest on = manifest(true);
        UUID request = UUID.randomUUID();
        List<ReservationManifest.Entry> entries = List.of(entry("{t1}:limitrule:key:2026-09", 1_000_000, 3));
        List<UUID> ids = on.prepare(request, "t1", entries);
        jdbc.update("delete from counter_reservation where counter_reservation_id = ?", ids.get(0));
        dev.pointsman.gateway.tenancy.UsageEventRepository ledger = ledger();
        assertThat(on.deliver(record(request, ids, entries, "0.000035", 3), ledger))
                .isEqualTo(dev.pointsman.gateway.tenancy.SettlementDelivery.Result.EVIDENCE_HELD);
        assertThat(jdbc.queryForObject("select count(*) from usage_events where event_id = ?", Long.class, request)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from usage_charges where event_id = ?", Long.class, request)).isZero();
        // The rows come back (a recovery re-created them from the evidence): the held record completes.
        on.prepare(request, "t1", entries);
        on.transition(ids, ReservationManifest.Transition.ADMITTED, 3);
        assertThat(on.deliver(record(request, ids, entries, "0.000035", 3), ledger))
                .isEqualTo(dev.pointsman.gateway.tenancy.SettlementDelivery.Result.SETTLED);
    }

    @Test
    void aCarriedRecordRestoresItsLedgerRowWhenARestoredDatabaseLostIt() {
        // Flag-off replay delivered the row; the database was restored to before that; the carried record - the whole
        // settled record - runs the full delivery: the row comes back with the charges, and only then is it done.
        ReservationManifest on = manifest(true);
        UUID request = UUID.randomUUID();
        List<ReservationManifest.Entry> entries = List.of(entry("{t1}:limitrule:key:2026-09", 1_000_000, 3));
        List<UUID> ids = on.prepare(request, "t1", entries);
        on.transition(ids, ReservationManifest.Transition.ADMITTED, 3);
        dev.pointsman.gateway.tenancy.UsageEventRepository ledger = ledger();
        jdbc.update("insert into usage_events (org_id, api_key_id, model, provider, prompt_tokens, completion_tokens, total_tokens, cost_usd,"
                + " cache_hit, status, origin, usage_provenance, event_id, request_id, created_at) values (?, ?, 'model', 'provider', 0, 0, 75,"
                + " 0.000035, false, 200, 'UPSTREAM', 'OBSERVED', ?, ?, now())", UUID.randomUUID(), UUID.randomUUID(), request, request);
        jdbc.update("delete from usage_events where event_id = ?", request);   // the restore
        assertThat(on.deliver(record(request, ids, entries, "0.000035", 3), ledger))
                .isEqualTo(dev.pointsman.gateway.tenancy.SettlementDelivery.Result.SETTLED);
        assertThat(jdbc.queryForObject("select count(*) from usage_events where event_id = ?", Long.class, request)).as("restored").isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from usage_charges where event_id = ?", Long.class, request)).isEqualTo(1);
        assertThat(states(ids)).containsOnly("SETTLED");
    }

    @Test
    void aLiveDeliveryAndAReplayOfTheSameRecordSerializeAndLandOnce() throws Exception {
        ReservationManifest on = manifest(true);
        UUID request = UUID.randomUUID();
        List<ReservationManifest.Entry> entries = List.of(entry("{t1}:limitrule:key:2026-09", 1_000_000, 3), entry("{t1}:limitrule:org:2026-09", 1_000_000, 3));
        List<UUID> ids = on.prepare(request, "t1", entries);
        on.transition(ids, ReservationManifest.Transition.ADMITTED, 3);
        java.util.concurrent.CyclicBarrier go = new java.util.concurrent.CyclicBarrier(2);
        java.util.List<dev.pointsman.gateway.tenancy.SettlementDelivery.Result> results = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        java.util.List<Throwable> failures = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        Runnable one = () -> {
            try {
                go.await();
                results.add(on.deliver(record(request, ids, entries, "0.000035", 3), ledger()));
            } catch (Throwable t) {
                failures.add(t);
            }
        };
        Thread a = new Thread(one, "live"); Thread b = new Thread(one, "replay");
        a.start(); b.start(); a.join(30_000); b.join(30_000);
        assertThat(failures).isEmpty();
        assertThat(results).containsExactlyInAnyOrder(dev.pointsman.gateway.tenancy.SettlementDelivery.Result.SETTLED,
                dev.pointsman.gateway.tenancy.SettlementDelivery.Result.ALREADY_SETTLED);
        assertThat(jdbc.queryForObject("select count(*) from usage_events where event_id = ?", Long.class, request)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from usage_charges where event_id = ?", Long.class, request)).isEqualTo(2);
    }

    @Test
    void theManifestRefusesToBootWithoutTheJournal() {
        ObjectProvider<JdbcTemplate> j = mock(ObjectProvider.class);
        ObjectProvider<org.springframework.transaction.PlatformTransactionManager> t = mock(ObjectProvider.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ReservationManifest(true, j, t, new SimpleMeterRegistry(), "", 35, false, 3_600_000L))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("journal-directory");
        assertThat(new ReservationManifest(false, j, t, new SimpleMeterRegistry(), "", 35, false, 3_600_000L).enabled()).as("off needs nothing").isFalse();
    }

    @Test
    void aRolledBackDeliveryLeavesNoRowNoChargeAndNoApplyState() {
        // What survives a failed S1 is not these rows (design 6b: the journal's settled record is what replays).
        ReservationManifest on = manifest(true);
        UUID request = UUID.randomUUID();
        List<ReservationManifest.Entry> entries = List.of(entry("{t1}:limitrule:key:2026-09", 1_000_000, 3));
        List<UUID> ids = on.prepare(request, "t1", entries);
        on.transition(ids, ReservationManifest.Transition.ADMITTED, 3);
        jdbc.execute("alter table counter_reservation add constraint bench_no_settle check (state <> 'SETTLED') not valid");
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> on.deliver(record(request, ids, entries, "0.000035", 3), ledger()))
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThat(jdbc.queryForObject("select count(*) from usage_events where event_id = ?", Long.class, request))
                    .as("the row inserted earlier in the same transaction rolled back with it").isZero();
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

    /** v1 qualification gate 2 pause drill (25 September 2026): the RELEASED row is the release's durable INTENT, written
     *  before the counter moves, so a release whose store call then fails is still findable - it was a bare RELEASED
     *  that nothing ever revisited, with its hold still on the counter. */
    @Test
    void aReleaseIsRecordedAsAPendingIntentBeforeTheCounterMoves() {
        ReservationManifest on = manifest(true);
        List<UUID> released = on.prepare(UUID.randomUUID(), "t1", List.of(entry("{t1}:limitrule:key:2026-09", 500_000, 3)));
        on.transition(released, ReservationManifest.Transition.ADMITTED, 3);
        on.transition(released, ReservationManifest.Transition.RELEASED, 3);
        assertThat(states(released)).containsOnly("RELEASED");
        assertThat(applyStatuses(released)).containsOnly("release_pending");
    }

    @Test
    void aReleaseOutcomeCompletesThePendingIntentOnceAndNeverOverwritesAnother() {
        ReservationManifest on = manifest(true);
        List<UUID> released = on.prepare(UUID.randomUUID(), "t1", List.of(entry("{t1}:limitrule:key:2026-09", 500_000, 3)));
        on.transition(released, ReservationManifest.Transition.ADMITTED, 3);
        on.transition(released, ReservationManifest.Transition.RELEASED, 3);
        on.releaseOutcome(released, "released");
        on.releaseOutcome(released, "reserve_unresolved:marker_expired");
        assertThat(applyStatuses(released)).containsOnly("released");
    }

    private List<String> applyStatuses(List<UUID> ids) {
        return ids.stream().map(id -> jdbc.queryForObject("select apply_status from counter_reservation where counter_reservation_id = ?", String.class, id)).toList();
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

    @org.junit.jupiter.api.io.TempDir java.nio.file.Path journalDir;

    private List<java.nio.file.Path> carriedRecords(UUID request) throws java.io.IOException {
        try (var paths = java.nio.file.Files.walk(journalDir)) {
            return paths.filter(p -> p.getFileName().toString().equals(request + ".reservation")).toList();
        }
    }

    /** The reviewer's sequence, END TO END through the real journal: flag-off replay delivers the ledger row and carries
     *  the record over; PostgreSQL is restored to before that delivery (the row is gone, the reservation rows remain);
     *  a flag-on replay runs the full delivery on the carried record - the row comes back with the charges - and only
     *  then is the obligation acknowledged. */
    @Test
    void aFlagOffDeliveryThenARestoreThenAFlagOnReplayRestoresTheRowAndCompletesTheSettlement() throws Exception {
        ReservationManifest on = manifest(true);
        UUID request = UUID.randomUUID();
        List<ReservationManifest.Entry> entries = List.of(entry("{t1}:limitrule:key:2026-09", 1_000_000, 3));
        List<UUID> ids = on.prepare(request, "t1", entries);
        on.transition(ids, ReservationManifest.Transition.ADMITTED, 3);
        dev.pointsman.gateway.tenancy.UsageEventRepository ledger = ledger();
        try (var journal = new dev.pointsman.gateway.tenancy.UsageJournal(ledger, new SimpleMeterRegistry(), journalDir.toString(), 10)) {
            journal.append(record(request, ids, entries, "0.000035", 3));
            journal.replay();   // the manifest OFF: the ledger row lands, the record is carried over
            assertThat(jdbc.queryForObject("select count(*) from usage_events where event_id = ?", Long.class, request)).isEqualTo(1);
            List<java.nio.file.Path> carried = carriedRecords(request);
            assertThat(carried).as("exactly one carried obligation in the journal namespace").hasSize(1);
            java.nio.file.Path carriedPath = carried.getFirst();
            assertThat(carriedPath.getParent().getParent()).isEqualTo(journalDir);
            assertThat(carriedPath.getParent().getFileName().toString()).matches("s[0-9a-f]{2}");
            assertThat(java.nio.file.Files.isRegularFile(carriedPath, java.nio.file.LinkOption.NOFOLLOW_LINKS)).isTrue();
            assertThat(states(ids)).containsOnly("ADMITTED");
            jdbc.update("delete from usage_events where event_id = ?", request);   // PostgreSQL restored to before the delivery
            journal.setSettlementDelivery(on);   // the manifest ON again
            journal.replay();
            assertThat(jdbc.queryForObject("select count(*) from usage_events where event_id = ?", Long.class, request)).as("the row restored").isEqualTo(1);
            assertThat(jdbc.queryForObject("select count(*) from usage_charges where event_id = ? and micros = 35", Long.class, request)).isEqualTo(1);
            assertThat(states(ids)).containsOnly("SETTLED");
            assertThat(java.nio.file.Files.exists(carriedPath, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    .as("the exact carried file is acknowledged only after settlement").isFalse();
            assertThat(carriedRecords(request)).as("no relocated or duplicate carried obligation remains").isEmpty();
            assertThat(journal.pending()).isZero();
        }
    }

    @SuppressWarnings("unchecked")
    private ReservationManifest transactionFirst() {
        ObjectProvider<JdbcTemplate> j = mock(ObjectProvider.class);
        when(j.getIfAvailable()).thenReturn(jdbc);
        ObjectProvider<org.springframework.transaction.PlatformTransactionManager> t = mock(ObjectProvider.class);
        when(t.getIfAvailable()).thenReturn(txm);
        return new ReservationManifest(true, j, t, new SimpleMeterRegistry(), "/var/lib/pointsman/journal", 35, true, 3_600_000L);
    }

    /** Slice S4b: a DEFERRED counter lands as an OWED operation with its identity fixed in the settlement transaction;
     *  a counter whose actual equals its reservation owes nothing. */
    @Test
    void aDeferredAdjustmentIsWrittenOwedWithTheOperationsIdentityAndNoDeltaOwesNothing() {
        ReservationManifest on = transactionFirst();
        UUID request = UUID.randomUUID();
        List<ReservationManifest.Entry> entries = List.of(entry("{t1}:limitrule:key:2026-09", 1_000_000, 3), entry("{t1}:limitrule:org:2026-09", 35, 3));
        List<UUID> ids = on.prepare(request, "t1", entries);
        on.transition(ids, ReservationManifest.Transition.ADMITTED, 3);
        long before = System.currentTimeMillis();
        assertThat(on.deliver(record(request, ids, entries, "0.000035", 3, "DEFERRED", "DEFERRED"), ledger()))
                .isEqualTo(dev.pointsman.gateway.tenancy.SettlementDelivery.Result.SETTLED);
        Map<String, Object> owed = jdbc.queryForMap("select apply_state, apply_status, apply_delta_micros, op_created_ms, op_lifetime_ms, op_bucket_ms"
                + " from counter_reservation where counter_reservation_id = ?", ids.get(0));
        assertThat(owed.get("apply_state")).isEqualTo("OWED");
        assertThat(owed.get("apply_status")).isNull();
        assertThat(((Number) owed.get("apply_delta_micros")).longValue()).isEqualTo(35 - 1_000_000);
        assertThat(((Number) owed.get("op_created_ms")).longValue()).isBetween(before, System.currentTimeMillis());
        assertThat(((Number) owed.get("op_lifetime_ms")).longValue()).isEqualTo(3_600_000L);
        assertThat(((Number) owed.get("op_bucket_ms")).longValue()).isEqualTo(3_600_000L);
        Map<String, Object> none = jdbc.queryForMap("select apply_state, apply_status, apply_delta_micros from counter_reservation where counter_reservation_id = ?", ids.get(1));
        assertThat(none.get("apply_state")).isEqualTo("APPLIED");
        assertThat(none.get("apply_status")).isEqualTo("no_delta");
        // The replay after a lost acknowledgement changes nothing: the operation keeps its first identity.
        assertThat(on.deliver(record(request, ids, entries, "0.000035", 3, "DEFERRED", "DEFERRED"), ledger()))
                .isEqualTo(dev.pointsman.gateway.tenancy.SettlementDelivery.Result.ALREADY_SETTLED);
        assertThat(jdbc.queryForObject("select op_created_ms from counter_reservation where counter_reservation_id = ?", Long.class, ids.get(0)))
                .isEqualTo(((Number) owed.get("op_created_ms")).longValue());
    }

    @Test
    void aConflictingLastChargeRollsBackEveryNewSiblingAndTheLedger() {
        ReservationManifest on = transactionFirst();
        UUID request = UUID.randomUUID();
        List<ReservationManifest.Entry> entries = java.util.stream.IntStream.range(0, 12)
                .mapToObj(i -> entry("{t1}:limitrule:batch-" + i + ":2026-09", 1_000_000, 3)).toList();
        List<UUID> ids = on.prepare(request, "t1", entries);
        on.transition(ids, ReservationManifest.Transition.ADMITTED, 3);
        jdbc.update("insert into usage_charges (event_id, counter_reservation_id, counter_key, rule_id, bucket_id, micros, generation, evidence_seq)"
                + " values (?, ?, ?, ?, ?, 99, 3, nextval('evidence_seq_seq'))", request, ids.getLast(),
                entries.getLast().counterKey(), entries.getLast().ruleId(), entries.getLast().bucketId());
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> on.deliver(
                record(request, ids, entries, "0.000035", 3), ledger()))
                .isInstanceOf(dev.pointsman.gateway.tenancy.SettlementDelivery.SettlementConflictException.class);
        assertThat(jdbc.queryForObject("select count(*) from usage_events where event_id = ?", Long.class, request)).isZero();
        assertThat(jdbc.queryForList("select micros from usage_charges where event_id = ?", Long.class, request)).containsExactly(99L);
        assertThat(states(ids)).containsOnly("ADMITTED");
    }

    @Test
    void mixedDeferredAndLegacySiblingsCommitAndReplayWithoutChangingTheirEvidence() {
        ReservationManifest on = transactionFirst();
        UUID request = UUID.randomUUID();
        List<ReservationManifest.Entry> entries = List.of(entry("{t1}:mixed:a", 100, 3),
                entry("{t1}:mixed:b", 35, 3), entry("{t1}:mixed:c", 100, 3));
        List<UUID> ids = on.prepare(request, "t1", entries);
        on.transition(ids, ReservationManifest.Transition.ADMITTED, 3);
        var event = record(request, ids, entries, "0.000035", 3, "DEFERRED", "DEFERRED", "FENCED");
        assertThat(on.deliver(event, ledger())).isEqualTo(dev.pointsman.gateway.tenancy.SettlementDelivery.Result.SETTLED);
        var before = jdbc.queryForList("select * from counter_reservation where request_id = ? order by counter_key", request);
        assertThat(before.stream().map(r -> r.get("apply_state")).toList()).containsExactly("OWED", "APPLIED", "LEGACY_FENCED");
        assertThat(on.deliver(event, ledger())).isEqualTo(dev.pointsman.gateway.tenancy.SettlementDelivery.Result.ALREADY_SETTLED);
        assertThat(jdbc.queryForList("select * from counter_reservation where request_id = ? order by counter_key", request)).isEqualTo(before);
        assertThat(jdbc.queryForObject("select count(*) from usage_charges where event_id = ?", Long.class, request)).isEqualTo(3);
    }

    @Test
    void transactionFirstRefusesToBootWithoutTheManifest() {
        ObjectProvider<JdbcTemplate> j = mock(ObjectProvider.class);
        ObjectProvider<org.springframework.transaction.PlatformTransactionManager> t = mock(ObjectProvider.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ReservationManifest(false, j, t, new SimpleMeterRegistry(), "/j", 35, true, 3_600_000L))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("transaction-first");
    }

    // ── fast-refusal v6: the PREPARE deadline, against the real database ─────────────────────────────────────────

    /** Holds every insert into counter_reservation, as a halted disk holds the commit, until closed. */
    private java.sql.Connection holdInserts() throws Exception {
        java.sql.Connection c = java.sql.DriverManager.getConnection(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        c.setAutoCommit(false);
        try (var s = c.createStatement()) {
            s.execute("lock table counter_reservation in exclusive mode");
        }
        return c;
    }

    private static double outcome(io.micrometer.core.instrument.MeterRegistry m, String outcome) {
        var c = m.find(ManifestPrepareDeadline.METER).tag("outcome", outcome).counter();
        return c == null ? 0 : c.count();
    }

    private List<String> statesOf(UUID request) {
        return jdbc.queryForList("select state from counter_reservation where request_id = ?", String.class, request);
    }

    private List<String> awaitStates(UUID request, int rows) throws InterruptedException {
        long end = System.currentTimeMillis() + 15_000;
        List<String> s = statesOf(request);
        while ((s.size() < rows || s.contains("PREPARED")) && System.currentTimeMillis() < end) {
            Thread.sleep(50);
            s = statesOf(request);
        }
        return s;
    }

    /** Runs the bounded PREPARE on another thread and waits at most {@code seconds} for it to return or throw. */
    private static Object boundedCall(java.util.concurrent.Callable<Object> call, long seconds) throws Exception {
        var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();   // never closed-and-awaited: the
        try {                                                                          // call may be held by the test
            var f = pool.submit(() -> {
                try {
                    return call.call();
                } catch (Exception e) {
                    return e;
                }
            });
            try {
                return f.get(seconds, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException held) {
                return held;
            }
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void aPrepareHeldPastItsDeadlineIsRefusedAndTheRowsItWritesLaterAreRefused() throws Exception {
        ReservationManifest on = manifest(true);
        on.prepare(UUID.randomUUID(), "t1", List.of(entry("{t1}:limitrule:warm:2026-09", 1, 3)));   // the table exists
        var meters = new SimpleMeterRegistry();
        var bound = new ManifestPrepareDeadline(meters, 300);
        UUID request = UUID.randomUUID();
        List<ReservationManifest.Entry> entries = List.of(entry("{t1}:limitrule:key:2026-09", 2_465, 3), entry("{t1}:limitrule:org:2026-09", 2_465, 3));
        java.sql.Connection hold = holdInserts();
        Object result;
        try {
            result = boundedCall(() -> bound.prepare(on, request, "t1", entries, System.nanoTime()), 10);
            assertThat(result).as("the request gave up while the write was still held")
                    .isInstanceOf(ManifestPrepareDeadline.PrepareDeadlineException.class);
            assertThat(statesOf(request)).as("nothing durable yet").isEmpty();
        } finally {
            hold.rollback();   // the disk comes back: the held insert commits
            hold.close();
        }
        assertThat(awaitStates(request, 2)).as("the late rows are REFUSED, never left for a reserve").containsExactly("REFUSED", "REFUSED");
        assertThat(jdbc.queryForObject("select coalesce(sum(settled_micros), 0) from counter_reservation where request_id = ?", Long.class, request)).isZero();
        assertThat(outcome(meters, "refused")).isEqualTo(1.0);
        assertThat(outcome(meters, "late_rows_refused")).isEqualTo(1.0);
        assertThat(outcome(meters, "finished_at_the_deadline")).isZero();
    }

    @Test
    void theDeadlineCountsFromTheRequestsArrivalNotFromThePrepareCall() throws Exception {
        ReservationManifest on = manifest(true);
        on.prepare(UUID.randomUUID(), "t1", List.of(entry("{t1}:limitrule:warm:2026-09", 1, 3)));
        var bound = new ManifestPrepareDeadline(new SimpleMeterRegistry(), 1_000);
        UUID request = UUID.randomUUID();
        java.sql.Connection hold = holdInserts();
        long arrived = System.nanoTime() - java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(950);   // 50 ms left
        long t0 = System.nanoTime();
        Object result;
        try {
            result = boundedCall(() -> bound.prepare(on, request, "t1", List.of(entry("{t1}:limitrule:key:2026-09", 1, 3)), arrived), 10);
        } finally {
            hold.rollback();
            hold.close();
        }
        long tookMs = (System.nanoTime() - t0) / 1_000_000;
        assertThat(result).isInstanceOf(ManifestPrepareDeadline.PrepareDeadlineException.class);
        assertThat(tookMs).as("50 ms of the 1,000 ms were left at the call, not 1,000").isLessThan(700);
        assertThat(awaitStates(request, 1)).containsExactly("REFUSED");
    }

    @Test
    void aRequestAlreadyPastItsDeadlineWritesNothing() throws Exception {
        ReservationManifest on = manifest(true);
        var meters = new SimpleMeterRegistry();
        var bound = new ManifestPrepareDeadline(meters, 300);
        UUID request = UUID.randomUUID();
        long arrived = System.nanoTime() - java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(400);
        Object result = boundedCall(() -> bound.prepare(on, request, "t1", List.of(entry("{t1}:limitrule:key:2026-09", 1, 3)), arrived), 10);
        assertThat(result).isInstanceOf(ManifestPrepareDeadline.PrepareDeadlineException.class);
        Thread.sleep(300);
        assertThat(statesOf(request)).as("no PREPARE was started").isEmpty();
        assertThat(outcome(meters, "expired_before_prepare")).isEqualTo(1.0);
    }

    /** Control (passes before and after v6): a write in time is returned untouched, PREPARED, for the reserve. */
    @Test
    void aPrepareThatFinishesInTimeIsUntouched() throws Exception {
        ReservationManifest on = manifest(true);
        var meters = new SimpleMeterRegistry();
        UUID request = UUID.randomUUID();
        Object ids = boundedCall(() -> new ManifestPrepareDeadline(meters, 5_000).prepare(on, request, "t1",
                List.of(entry("{t1}:limitrule:key:2026-09", 1, 3)), System.nanoTime()), 10);
        assertThat(ids).isInstanceOf(List.class);
        assertThat(statesOf(request)).containsExactly("PREPARED");
        assertThat(outcome(meters, "refused") + outcome(meters, "late_rows_refused")).isZero();
    }

    /** Control (passes before and after v6): a write that fails in time keeps its own exception (the UNRECORDED path). */
    @Test
    void aPrepareFailureBeforeTheDeadlineKeepsItsOwnError() throws Exception {
        ReservationManifest broken = mock(ReservationManifest.class);
        when(broken.prepare(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenThrow(new org.springframework.transaction.CannotCreateTransactionException("no connection (test)"));
        Object result = boundedCall(() -> new ManifestPrepareDeadline(new SimpleMeterRegistry(), 5_000).prepare(broken, UUID.randomUUID(), "t1",
                List.of(entry("{t1}:limitrule:key:2026-09", 1, 3)), System.nanoTime()), 10);
        assertThat(result).isInstanceOf(org.springframework.transaction.CannotCreateTransactionException.class);
    }

    @Test
    void aWriteThatFailsAfterTheRequestGaveUpLeavesNothingToRefuse() throws Exception {
        var release = new java.util.concurrent.CountDownLatch(1);
        ReservationManifest failing = mock(ReservationManifest.class);
        when(failing.prepare(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> {
                    release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    throw new org.springframework.dao.QueryTimeoutException("the commit failed (test)");
                });
        Object result;
        try {
            result = boundedCall(() -> new ManifestPrepareDeadline(new SimpleMeterRegistry(), 200).prepare(failing, UUID.randomUUID(), "t1",
                    List.of(entry("{t1}:limitrule:key:2026-09", 1, 3)), System.nanoTime()), 5);
        } finally {
            release.countDown();
        }
        assertThat(result).isInstanceOf(ManifestPrepareDeadline.PrepareDeadlineException.class);
        Thread.sleep(300);
        org.mockito.Mockito.verify(failing, org.mockito.Mockito.never()).transition(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void aLateRefusalThatCannotBeWrittenIsRetriedOnceThenCounted() throws Exception {
        var release = new java.util.concurrent.CountDownLatch(1);
        ReservationManifest stuck = mock(ReservationManifest.class);
        List<UUID> rows = List.of(UUID.randomUUID());
        when(stuck.prepare(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> {
                    release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    return rows;
                });
        org.mockito.Mockito.doThrow(new org.springframework.dao.QueryTimeoutException("still down (test)"))
                .when(stuck).transition(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong());
        var meters = new SimpleMeterRegistry();
        Object result;
        try {
            result = boundedCall(() -> new ManifestPrepareDeadline(meters, 200, System::nanoTime,
                    java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor(), 50).prepare(stuck, UUID.randomUUID(), "t1",
                    List.of(entry("{t1}:limitrule:key:2026-09", 1, 3)), System.nanoTime()), 5);
        } finally {
            release.countDown();
        }
        assertThat(result).isInstanceOf(ManifestPrepareDeadline.PrepareDeadlineException.class);
        long end = System.currentTimeMillis() + 5_000;
        while (outcome(meters, "late_rows_left_prepared") == 0 && System.currentTimeMillis() < end) Thread.sleep(20);
        org.mockito.Mockito.verify(stuck, org.mockito.Mockito.times(2)).transition(rows, ReservationManifest.Transition.REFUSED, 3L);
        assertThat(outcome(meters, "late_rows_left_prepared")).isEqualTo(1.0);
        assertThat(outcome(meters, "late_rows_refused")).isZero();
    }
}
