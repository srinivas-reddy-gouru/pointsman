package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.tenancy.AdminAuditor;
import dev.pointsman.gateway.tenancy.SettlementReservation;
import dev.pointsman.gateway.tenancy.UsageJournal;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * STEP 3, B3: the per-counter evidence report and the attestation floor over real PostgreSQL (Flyway + the manifest's
 * own DDL) and real Redis. Every fixture is written row by row, so each expected number is computed here by hand from
 * the fixture, never read back from the code under test (STEP-03-RECOVERY-CONTRACT.md section 2 and 3, B3).
 */
class BudgetEvidenceServiceTest extends AbstractRedisStrategyTest {

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    static JdbcTemplate jdbc;
    static TransactionTemplate tx;
    static PlatformTransactionManager txManager;

    @BeforeAll
    static void migrate() {
        DriverManagerDataSource ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(ds);
        txManager = new DataSourceTransactionManager(ds);
        tx = new TransactionTemplate(txManager);
    }

    private final List<UsageJournal.HeldRecord> held = new ArrayList<>();
    private final List<UsageJournal.HeldRecord> archived = new ArrayList<>();
    private final List<String> archiveProblems = new ArrayList<>();
    private ReservationManifest manifest;
    private UsageJournal journal;
    private String tag;
    private final UUID rule = UUID.randomUUID();
    private static final Instant MONTH_START = Instant.parse("2026-10-01T00:00:00Z");

    @BeforeEach
    @SuppressWarnings("unchecked")
    void fixtures() {
        ObjectProvider<JdbcTemplate> j = mock(ObjectProvider.class);
        when(j.getIfAvailable()).thenReturn(jdbc);
        ObjectProvider<PlatformTransactionManager> t = mock(ObjectProvider.class);
        when(t.getIfAvailable()).thenReturn(txManager);
        manifest = new ReservationManifest(true, j, t, new SimpleMeterRegistry(), "/unused-journal", 35, false, 3_600_000L);
        for (String table : List.of("usage_charges", "counter_reservation", "budget_counter_init", "budget_held_inclusion", "budget_trust",
                "budget_recovery_scope", "budget_recovery_boundary")) {
            jdbc.update("delete from " + table);
        }
        journal = mock(UsageJournal.class);
        when(journal.enabled()).thenReturn(true);
        when(journal.heldRecords()).thenAnswer(i -> List.copyOf(held));
        when(journal.archivedHeld()).thenAnswer(i -> new UsageJournal.ArchivedScan(List.copyOf(archived),
                List.copyOf(archiveProblems)));
        tag = "org_" + UUID.randomUUID();   // '_' would be a LIKE wildcard: the report must not need escaping
        held.clear();
        archived.clear();
        archiveProblems.clear();
    }

    @SuppressWarnings("unchecked")
    private BudgetEvidenceService evidence(boolean manifestOn) {
        ObjectProvider<ReservationManifest> m = mock(ObjectProvider.class);
        when(m.getIfAvailable()).thenReturn(manifestOn ? manifest : null);
        ObjectProvider<UsageJournal> uj = mock(ObjectProvider.class);
        when(uj.getIfAvailable()).thenReturn(journal);
        ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> r = mock(ObjectProvider.class);
        when(r.getIfAvailable()).thenReturn(executor);
        return new BudgetEvidenceService(jdbc, m, uj, r, mock(ObjectProvider.class), new SimpleMeterRegistry());
    }

    private String key(String qualifier, Instant bucket) {
        return "{" + tag + "}:" + LimitRuleEngine.KEY_PREFIX + rule + (qualifier == null ? "" : ":" + qualifier) + ":"
                + bucket.toString().substring(0, 7);
    }

    private void trust(long generation, String state, Instant trustedAt) {
        jdbc.update("insert into budget_trust (tag, generation, state, max_durable_seq, trusted_at, activation_state,"
                + " activation_seq, updated_at) values (?, ?, ?, 0, ?, 'NONE', 0, now())", tag, generation, state,
                trustedAt == null ? null : Timestamp.from(trustedAt));
    }

    private void init(String key, long generation, long micros) {
        jdbc.update("insert into budget_counter_init (counter_key, generation, tag, bucket_id, initial_micros, basis,"
                + " evidence_ref, created_at) values (?, ?, ?, ?, ?, 'ATTESTED', 'fixture', now())",
                key, generation, tag, key.substring(key.lastIndexOf(':') + 1), micros);
    }

    private UUID row(String key, long generation, String state, long reserved, String applyState, String applyStatus,
                     Long delta, Instant periodStart) {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into counter_reservation (counter_reservation_id, request_id, instance_id, generation,"
                + " counter_key, rule_id, bucket_id, period_start, period_end, reserved_micros, upper_bound_micros, state,"
                + " apply_state, apply_status, apply_delta_micros) values (?, ?, 'fixture', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, UUID.randomUUID(), generation, key, rule, key.substring(key.lastIndexOf(':') + 1),
                Timestamp.from(periodStart), Timestamp.from(periodStart.plus(Duration.ofDays(31))), reserved, reserved,
                state, applyState, applyStatus, delta);
        return id;
    }

    /** A settled request on one counter: its row SETTLED and its one charge. */
    private void settled(String key, long generation, long reserved, long actual, String applyState) {
        UUID id = row(key, generation, "SETTLED", reserved, applyState, null, actual - reserved, MONTH_START);
        jdbc.update("update counter_reservation set settled_micros = ? where counter_reservation_id = ?", actual, id);
        jdbc.update("insert into usage_charges (event_id, counter_reservation_id, counter_key, rule_id, bucket_id, micros,"
                + " generation, evidence_seq) values (?, ?, ?, ?, ?, ?, ?, nextval('evidence_seq_seq'))",
                UUID.randomUUID(), id, key, rule, key.substring(key.lastIndexOf(':') + 1), actual, generation);
    }

    private void heldRecord(String forTag, String key, long generation, long micros) {
        SettlementReservation s = new SettlementReservation();
        s.tag = forTag;
        s.generation = generation;
        SettlementReservation.Counter c = new SettlementReservation.Counter();
        c.counterReservationId = UUID.randomUUID();
        c.counterKey = key;
        c.generation = generation;
        c.periodStartMs = MONTH_START.toEpochMilli();
        c.reservedMicros = micros;
        s.counters.add(c);
        held.add(new UsageJournal.HeldRecord(UUID.randomUUID(), "x.json", s, micros, "0".repeat(64)));
    }

    private static BudgetEvidenceService.Counter only(BudgetEvidenceService.Report r, String key) {
        return r.counters().stream().filter(c -> c.counterKey().equals(key)).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("EXACT: init + settled + outstanding on one key; the live Redis value is reported but never a bound")
    void anExactSingleCounter() {
        String k = key(null, MONTH_START);
        trust(2, "FENCED", Instant.now().minus(Duration.ofDays(3)));
        init(k, 2, 100_000);
        settled(k, 2, 40_000, 30_000, "APPLIED");
        settled(k, 2, 40_000, 20_000, "APPLIED");
        row(k, 2, "ADMITTED", 40_000, null, null, null, MONTH_START);
        row(k, 2, "REFUSED", 99_000, null, null, null, MONTH_START);   // never held the counter
        raw.opsForValue().set(k, "150000");
        raw.opsForSet().add(LimitRuleEngine.countersKey(tag), k);

        BudgetEvidenceService.Counter c = only(evidence(true).report(tag), k);
        assertThat(c.init()).isEqualTo(100_000);
        assertThat(c.settled()).isEqualTo(50_000);
        assertThat(c.settledCount()).isEqualTo(2);
        assertThat(c.outstanding()).isEqualTo(40_000);
        assertThat(c.lowerBound()).isEqualTo(190_000);
        assertThat(c.upperBound()).isEqualTo(190_000);
        assertThat(c.status()).isEqualTo(BudgetEvidenceService.Status.EXACT);
        assertThat(c.redis()).as("information only").isEqualTo(150_000);
    }

    @Test
    @DisplayName("Two keys under one org cap: the org counter holds both, each key counter its own, nothing summed twice")
    void twoKeysUnderOneOrgCap() {
        String org = key(null, MONTH_START);
        String keyA = key("key-a", MONTH_START);
        String keyB = key("key-b", MONTH_START);
        trust(1, "TRUSTED", Instant.now().minus(Duration.ofDays(40)));
        // request 1 on key A (10,000) and request 2 on key B (20,000): each touches its key counter and the org counter
        settled(org, 1, 15_000, 10_000, "APPLIED");
        settled(keyA, 1, 15_000, 10_000, "APPLIED");
        settled(org, 1, 25_000, 20_000, "APPLIED");
        settled(keyB, 1, 25_000, 20_000, "APPLIED");

        BudgetEvidenceService.Report r = evidence(true).report(tag);
        assertThat(r.counters()).hasSize(3);
        assertThat(only(r, org).lowerBound()).isEqualTo(30_000);
        assertThat(only(r, keyA).lowerBound()).isEqualTo(10_000);
        assertThat(only(r, keyB).lowerBound()).isEqualTo(20_000);
        assertThat(only(r, org).initBasis()).as("generation 1: an absent init is a new counter").isEqualTo("z");
    }

    @Test
    @DisplayName("BOUNDED: PREPARED, UNKNOWN and pending/unresolved releases count in [0, reserved]; a confirmed release does not")
    void uncertainRowsBoundTheCounter() {
        String k = key(null, MONTH_START);
        trust(2, "FENCED", Instant.now().minus(Duration.ofDays(3)));
        init(k, 2, 10_000);
        row(k, 2, "PREPARED", 1_000, null, null, null, MONTH_START);
        row(k, 2, "UNKNOWN", 2_000, null, null, null, MONTH_START);
        row(k, 2, "RELEASED", 4_000, null, ReservationManifest.RELEASE_PENDING, null, MONTH_START);
        row(k, 2, "RELEASED", 8_000, null, "reserve_unresolved:dispatched", null, MONTH_START);
        row(k, 2, "RELEASED", 16_000, null, "released", null, MONTH_START);

        BudgetEvidenceService.Counter c = only(evidence(true).report(tag), k);
        assertThat(c.status()).isEqualTo(BudgetEvidenceService.Status.BOUNDED);
        assertThat(c.uncertainCount()).isEqualTo(4);
        assertThat(c.lowerBound()).isEqualTo(10_000);
        assertThat(c.upperBound()).isEqualTo(10_000 + 1_000 + 2_000 + 4_000 + 8_000);
    }

    @Test
    @DisplayName("UNKNOWN init: a bucket older than the generation's trust has no floor; a bucket begun after it starts at zero")
    void anUnknownInitAndANewPeriod() {
        Instant trustedAt = MONTH_START.plus(Duration.ofDays(5));
        Instant nextMonth = Instant.parse("2026-11-01T00:00:00Z");
        String old = key(null, MONTH_START);
        String fresh = key(null, nextMonth);
        trust(3, "FENCED", trustedAt);
        row(old, 3, "ADMITTED", 7_000, null, null, null, MONTH_START);
        row(fresh, 3, "ADMITTED", 3_000, null, null, null, nextMonth);

        BudgetEvidenceService.Report r = evidence(true).report(tag);
        assertThat(only(r, old).status()).isEqualTo(BudgetEvidenceService.Status.UNKNOWN);
        assertThat(only(r, old).lowerBound()).isNull();
        assertThat(only(r, fresh).status()).isEqualTo(BudgetEvidenceService.Status.EXACT);
        assertThat(only(r, fresh).initBasis()).isEqualTo("z");
        assertThat(only(r, fresh).lowerBound()).isEqualTo(3_000);
    }

    @Test
    @DisplayName("Generation transition: the older generation's rows are covered by the attested init, never added again")
    void olderGenerationRowsAreExcluded() {
        String k = key(null, MONTH_START);
        trust(3, "FENCED", Instant.now().minus(Duration.ofDays(1)));
        settled(k, 2, 50_000, 50_000, "APPLIED");
        row(k, 2, "ADMITTED", 9_000, null, null, null, MONTH_START);
        settled(k, 2, 10_000, 25_000, "PRESERVED");
        init(k, 3, 500_000);
        settled(k, 3, 5_000, 4_000, "APPLIED");

        BudgetEvidenceService.Counter c = only(evidence(true).report(tag), k);
        assertThat(c.lowerBound()).isEqualTo(504_000);
        assertThat(c.deferredCount()).as("generation 2's PRESERVED delta is not G's").isZero();
    }

    @Test
    @DisplayName("Held: a settlement the restored database lost counts once until an attestation includes it; other tags' never")
    void aHeldRecordCountsOnceUntilIncluded() {
        String k = key(null, MONTH_START);
        trust(2, "FENCED", Instant.now().minus(Duration.ofDays(3)));
        init(k, 2, 100_000);
        heldRecord(tag, k, 2, 70_000);
        heldRecord(tag, k, 1, 5_000);                  // an older generation's record no attestation included: counts
        heldRecord("another-tag", k, 2, 1_000_000);    // never this tag's

        BudgetEvidenceService.Counter c = only(evidence(true).report(tag), k);
        assertThat(c.held()).isEqualTo(75_000);
        assertThat(c.heldCount()).isEqualTo(2);
        assertThat(c.lowerBound()).isEqualTo(175_000);

        // the attestation includes both for k, in its own transaction: they stop counting at the new generation
        attestation(mock(AdminAuditor.class), true).attest(tag, 2L, "ev", Map.of(k, 175_000L));
        assertThat(jdbc.queryForObject("select count(*) from budget_held_inclusion where tag = ? and counter_key = ?",
                Integer.class, tag, k)).isEqualTo(2);
        BudgetEvidenceService.Counter after = only(evidence(true).report(tag), k);
        assertThat(after.held()).isZero();
        assertThat(after.lowerBound()).as("the attested init carries it now").isEqualTo(175_000);
    }

    @Test
    @DisplayName("Generation reuse after a restore: inclusion, not the number, decides - a held record is never counted twice")
    void aReissuedGenerationDoesNotCountAnIncludedRecordAgain() {
        // The record was reserved at generation 3, which the restored database never saw (it holds generation 2).
        String k = key(null, MONTH_START);
        trust(2, "FENCED", Instant.now().minus(Duration.ofDays(3)));
        init(k, 2, 100_000);
        heldRecord(tag, k, 3, 40_000);
        BudgetEvidenceService service = evidence(true);
        assertThat(service.held().get(0).archivable()).isFalse();
        attestation(mock(AdminAuditor.class), true).attest(tag, 2L, "ev", Map.of(k, 140_000L));   // reissues generation 3
        assertThat(jdbc.queryForObject("select generation from budget_trust where tag = ?", Long.class, tag)).isEqualTo(3);
        BudgetEvidenceService.Counter c = only(service.report(tag), k);
        assertThat(c.held()).as("same generation number as the record, but included: not counted again").isZero();
        assertThat(c.lowerBound()).isEqualTo(140_000);
        assertThat(service.held().get(0).archivable()).as("archivable although generation 3 is not past 3").isTrue();
    }

    @Test
    @DisplayName("A held record naming two counters needs both included before it can be archived")
    void archiveNeedsEveryCounterIncluded() {
        String orgKey = key(null, MONTH_START);
        String keyA = key("key-a", MONTH_START);
        trust(2, "FENCED", Instant.now().minus(Duration.ofDays(3)));
        init(orgKey, 2, 0);
        init(keyA, 2, 0);
        SettlementReservation s = new SettlementReservation();
        s.tag = tag; s.generation = 2;
        for (String key : List.of(orgKey, keyA)) {
            SettlementReservation.Counter c = new SettlementReservation.Counter();
            c.counterReservationId = UUID.randomUUID(); c.counterKey = key; c.generation = 2;
            c.periodStartMs = MONTH_START.toEpochMilli(); c.reservedMicros = 9_000;
            s.counters.add(c);
        }
        UUID event = UUID.randomUUID();
        held.add(new UsageJournal.HeldRecord(event, "x.json", s, 9_000, "1".repeat(64)));
        attestation(mock(AdminAuditor.class), true).attest(tag, 2L, "ev", Map.of(orgKey, 9_000L));   // keyA omitted
        BudgetEvidenceService service = evidence(true);
        assertThat(service.held().get(0).includedFor()).containsExactly(orgKey);
        assertThatThrownBy(() -> service.archive(event, "ev")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(keyA);
        assertThat(only(service.report(tag), keyA).held()).as("still counted where it was not included").isEqualTo(9_000);
        org.mockito.Mockito.verify(journal, org.mockito.Mockito.never()).archiveHeld(any());
    }

    @Test
    @DisplayName("Deferred: an OWED adjustment is shown, its actual already in settled")
    void aDeferredAdjustmentIsInformational() {
        String k = key(null, MONTH_START);
        trust(2, "TRUSTED", Instant.now().minus(Duration.ofDays(3)));
        init(k, 2, 0);
        settled(k, 2, 10_000, 25_000, "OWED");

        BudgetEvidenceService.Counter c = only(evidence(true).report(tag), k);
        assertThat(c.deferredCount()).isEqualTo(1);
        assertThat(c.deferredDelta()).isEqualTo(15_000);
        assertThat(c.lowerBound()).as("counted once, as settled").isEqualTo(25_000);
    }

    @Test
    @DisplayName("Without the manifest every counter is UNKNOWN; an open boundary says the backup gap is not observable")
    void manifestOffAndAnOpenBoundary() {
        String k = key(null, MONTH_START);
        trust(2, "FENCED", Instant.now().minus(Duration.ofDays(3)));
        init(k, 2, 100_000);
        jdbc.update("insert into budget_recovery_boundary (id, source, source_ref, boundary_at) values (?, 'DECLARED_RESTORE',"
                + " 'r-1', now())", UUID.randomUUID());

        BudgetEvidenceService.Report off = evidence(false).report(tag);
        assertThat(only(off, k).status()).isEqualTo(BudgetEvidenceService.Status.UNKNOWN);
        assertThat(only(off, k).lowerBound()).isNull();
        assertThat(off.backupGap()).startsWith("not observable");
        assertThatThrownBy(() -> evidence(true).report("no-such-tag")).isInstanceOf(java.util.NoSuchElementException.class);
    }

    // ── P4: the attestation floor ────────────────────────────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private BudgetAttestationService attestation(AdminAuditor auditor, boolean manifestOn) {
        ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> r = mock(ObjectProvider.class);
        ObjectProvider<BudgetTrustStore> stores = mock(ObjectProvider.class);   // no store: activation is not under test
        BudgetEvidenceService report = evidence(manifestOn);   // built first: no stubbing inside a stubbing
        ObjectProvider<BudgetEvidenceService> e = mock(ObjectProvider.class);
        when(e.getIfAvailable()).thenReturn(report);
        return new BudgetAttestationService(jdbc, tx, auditor, r, stores, new SimpleMeterRegistry(), e);
    }

    @Test
    @DisplayName("P4: below a known floor is refused and changes nothing; at the floor and at the cap are accepted")
    void theFloorRefusesAnUnderAttestation() {
        String k = key(null, MONTH_START);
        trust(2, "FENCED", Instant.now().minus(Duration.ofDays(3)));
        init(k, 2, 100_000);
        settled(k, 2, 40_000, 30_000, "APPLIED");
        heldRecord(tag, k, 2, 20_000);   // floor = 150,000

        AdminAuditor auditor = mock(AdminAuditor.class);
        assertThatThrownBy(() -> attestation(auditor, true).attest(tag, 2L, "ev-1", Map.of(k, 149_999L)))
                .isInstanceOf(BudgetAttestationService.BelowEvidenceFloor.class)
                .hasMessageContaining("150000");
        assertThat(jdbc.queryForObject("select generation from budget_trust where tag = ?", Long.class, tag))
                .as("refused before anything changed").isEqualTo(2);
        assertThat(jdbc.queryForObject("select count(*) from budget_counter_init where tag = ? and generation = 3",
                Integer.class, tag)).isZero();

        BudgetAttestationService.Attested at = attestation(auditor, true).attest(tag, 2L, "ev-1", Map.of(k, 150_000L));
        assertThat(at.generation()).isEqualTo(3);
        ArgumentCaptor<Map<String, Object>> details = ArgumentCaptor.forClass(Map.class);
        verify(auditor).record(eq("budget.attest"), eq("budget_tag"), eq(tag), details.capture());
        assertThat(details.getValue().get("evidence_status")).isEqualTo("{EXACT=1}");
    }

    @Test
    @DisplayName("P4: a cap-level (conservative exhaustion) balance is always above the floor")
    void aCapLevelAttestationIsAccepted() {
        String k = key(null, MONTH_START);
        trust(2, "FENCED", Instant.now().minus(Duration.ofDays(3)));
        init(k, 2, 100_000);
        settled(k, 2, 40_000, 30_000, "APPLIED");
        assertThat(attestation(mock(AdminAuditor.class), true).attest(tag, 2L, "cap", Map.of(k, 1_000_000L)).generation())
                .isEqualTo(3);
    }

    @Test
    @DisplayName("P4: an UNKNOWN init has no full floor; its known terms still bind, and its status is audited")
    @SuppressWarnings("unchecked")
    void anUnknownFloorIsAcceptedAndAudited() {
        Instant trustedAt = MONTH_START.plus(Duration.ofDays(5));
        String k = key(null, MONTH_START);
        String omitted = key("other", MONTH_START);
        trust(3, "FENCED", trustedAt);
        row(k, 3, "ADMITTED", 7_000, null, null, null, MONTH_START);
        heldRecord(tag, k, 3, 2_000);
        row(omitted, 3, "ADMITTED", 1_000, null, null, null, MONTH_START);
        BudgetEvidenceService.Counter c = only(evidence(true).report(tag), k);
        assertThat(c.lowerBound()).isNull();
        assertThat(c.attestationFloor()).as("outstanding + held: init can only add to it").isEqualTo(9_000);
        AdminAuditor auditor = mock(AdminAuditor.class);
        assertThatThrownBy(() -> attestation(auditor, true).attest(tag, 3L, "ev-u", Map.of(k, 8_999L)))
                .isInstanceOf(BudgetAttestationService.BelowEvidenceFloor.class).hasMessageContaining("UNKNOWN");
        attestation(auditor, true).attest(tag, 3L, "ev-u", Map.of(k, 9_000L));
        assertThat(jdbc.queryForObject("select count(*) from budget_held_inclusion where tag = ?", Integer.class, tag))
                .as("the held record is inside the accepted balance").isEqualTo(1);
        ArgumentCaptor<Map<String, Object>> details = ArgumentCaptor.forClass(Map.class);
        verify(auditor).record(eq("budget.attest"), anyString(), anyString(), details.capture());
        assertThat((String) details.getValue().get("evidence_status"))
                .isEqualTo("{OMITTED_FENCES_IF_USED=1, UNKNOWN=1}");
    }

    @Test
    @DisplayName("P4: a stale generation is still refused first; with the manifest off the floor is not computable")
    void staleGenerationAndManifestOff() {
        String k = key(null, MONTH_START);
        trust(2, "FENCED", Instant.now().minus(Duration.ofDays(3)));
        init(k, 2, 100_000);
        settled(k, 2, 40_000, 30_000, "APPLIED");
        assertThatThrownBy(() -> attestation(mock(AdminAuditor.class), true).attest(tag, 1L, "ev", Map.of(k, 0L)))
                .isInstanceOf(IllegalStateException.class).isNotInstanceOf(BudgetAttestationService.BelowEvidenceFloor.class);
        AdminAuditor auditor = mock(AdminAuditor.class);
        attestation(auditor, false).attest(tag, 2L, "ev", Map.of(k, 0L));
        verify(auditor).record(eq("budget.attest"), anyString(), anyString(), any());
    }
    // ── B4 (P3): held evidence archive gate ──────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("P3: archive is refused until an attestation included the record, then archives once")
    void archiveWaitsForTheAttestationThatIncludesTheRecord() {
        String k = key(null, MONTH_START);
        trust(2, "FENCED", Instant.now().minus(Duration.ofDays(3)));
        init(k, 2, 100_000);
        heldRecord(tag, k, 2, 70_000);
        UUID event = held.get(0).eventId();
        BudgetEvidenceService service = evidence(true);

        assertThat(service.held()).singleElement().satisfies(h -> {
            assertThat(h.archivable()).isFalse();
            assertThat(h.costMicros()).isEqualTo(70_000);
            assertThat(h.counters()).containsExactly(k);
        });
        assertThatThrownBy(() -> service.archive(event, "ev")).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("attest the tag including it");
        org.mockito.Mockito.verify(journal, org.mockito.Mockito.never()).archiveHeld(any());
        assertThatThrownBy(() -> service.archive(event, " ")).isInstanceOf(IllegalArgumentException.class);

        attestation(mock(AdminAuditor.class), true).attest(tag, 2L, "ev-held", Map.of(k, 170_000L));
        when(journal.archiveHeld(event)).thenReturn(UsageJournal.Archive.ARCHIVED);
        assertThat(service.held().get(0).archivable()).isTrue();
        BudgetEvidenceService.Archived archived = service.archive(event, "ev-held");
        assertThat(archived.outcome()).isEqualTo("ARCHIVED");
        assertThat(archived.sha256()).isEqualTo("0".repeat(64));

        held.clear();   // the journal no longer holds it
        when(journal.archiveHeld(event)).thenReturn(UsageJournal.Archive.ALREADY_ARCHIVED);
        assertThat(service.archive(event, "ev-held").outcome()).as("a repeat is a no-op").isEqualTo("ALREADY_ARCHIVED");
        when(journal.archiveHeld(any())).thenReturn(UsageJournal.Archive.NOT_HELD);
        assertThatThrownBy(() -> service.archive(UUID.randomUUID(), "ev")).isInstanceOf(java.util.NoSuchElementException.class);
    }

    @Test
    @DisplayName("P5: the not-trusted gauge counts FENCED and RECOVERING tags and drops when one is attested")
    void theNotTrustedGaugeFollowsTheTrustRows() {
        String k = key(null, MONTH_START);
        trust(2, "FENCED", Instant.now().minus(Duration.ofDays(3)));
        init(k, 2, 0);
        BudgetEvidenceService service = evidence(true);
        service.refreshNotTrusted();
        assertThat(service.notTrustedGauge()).isEqualTo(1);
        attestation(mock(AdminAuditor.class), true).attest(tag, 2L, "ev", Map.of(k, 0L));
        service.refreshNotTrusted();
        assertThat(service.notTrustedGauge()).isZero();
    }

    // ── review 49, F4: archived evidence after a restore to before its inclusion ───────────────────────────────

    /** What a PostgreSQL restore to before the attestation does to these tables: the generation and its attested
     *  balances, and the inclusions that attestation wrote, are gone; the journal volume (and its archive) is not. */
    private void restoreDatabaseToBefore(long generation, String key, long init) {
        jdbc.update("delete from budget_held_inclusion where tag = ?", tag);
        jdbc.update("delete from budget_counter_init where tag = ? and generation > ?", tag, generation);
        jdbc.update("update budget_trust set generation = ?, state = 'FENCED', fence_reason = 'declared_restore' where tag = ?",
                generation, tag);
        assertThat(jdbc.queryForObject("select initial_micros from budget_counter_init where counter_key = ? and generation = ?",
                Long.class, key, generation)).isEqualTo(init);
    }

    @Test
    @DisplayName("F4: archived after attestation, then a restore to before it - the archive counts once, is re-included, never twice")
    void anArchivedRecordCountsAgainOnceAfterARestoreToBeforeItsInclusion() {
        String k = key(null, MONTH_START);
        trust(2, "FENCED", Instant.now().minus(Duration.ofDays(3)));
        init(k, 2, 100_000);
        heldRecord(tag, k, 2, 70_000);
        BudgetEvidenceService service = evidence(true);
        attestation(mock(AdminAuditor.class), true).attest(tag, 2L, "ev-1", Map.of(k, 170_000L));
        archived.add(held.remove(0));   // the operator archived it once it was included
        assertThat(only(service.report(tag), k).held()).as("included: carried by generation 3's balance").isZero();
        assertThat(service.held()).as("resolved archived records are not listed").isEmpty();

        restoreDatabaseToBefore(2, k, 100_000);
        BudgetEvidenceService.Counter c = only(service.report(tag), k);
        assertThat(c.held()).as("the archive is the only evidence left: counted, once").isEqualTo(70_000);
        assertThat(c.heldCount()).isEqualTo(1);
        assertThat(c.heldRecords()).singleElement().satisfies(h -> assertThat(h.archived()).isTrue());
        assertThat(c.attestationFloor()).isEqualTo(170_000);
        assertThat(service.held()).singleElement().satisfies(h -> {
            assertThat(h.archived()).isTrue();
            assertThat(h.archivable()).isFalse();
        });
        assertThatThrownBy(() -> attestation(mock(AdminAuditor.class), true).attest(tag, 2L, "ev-2", Map.of(k, 169_999L)))
                .isInstanceOf(BudgetAttestationService.BelowEvidenceFloor.class);
        attestation(mock(AdminAuditor.class), true).attest(tag, 2L, "ev-2", Map.of(k, 170_000L));
        assertThat(only(service.report(tag), k).held()).as("re-included by the new attestation").isZero();
        assertThat(jdbc.queryForObject("select count(*) from budget_held_inclusion where tag = ?", Integer.class, tag))
                .isEqualTo(1);
        org.mockito.Mockito.verify(journal, org.mockito.Mockito.never()).archiveHeld(any());   // nothing replayed or moved

        // the same procedure again (another restore to before it): counted once again, never twice
        restoreDatabaseToBefore(2, k, 100_000);
        assertThat(only(service.report(tag), k).held()).isEqualTo(70_000);
        assertThat(only(service.report(tag), k).heldCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("F4: a record both live and archived is counted once; corrupt or conflicting archive evidence refuses attestation")
    void corruptOrConflictingArchiveEvidenceRefusesAttestation() {
        String k = key(null, MONTH_START);
        trust(2, "FENCED", Instant.now().minus(Duration.ofDays(3)));
        init(k, 2, 100_000);
        heldRecord(tag, k, 2, 70_000);
        archived.add(held.get(0));   // the scan reports this as a problem in production; the count must still be once
        BudgetEvidenceService service = evidence(true);
        assertThat(only(service.report(tag), k).heldCount()).isEqualTo(1);
        archiveProblems.add("x.held.json: bytes do not match the name's sha256");
        assertThat(service.report(tag).archiveProblems()).containsExactly("x.held.json: bytes do not match the name's sha256");
        assertThatThrownBy(() -> attestation(mock(AdminAuditor.class), true).attest(tag, 2L, "ev", Map.of(k, 1_000_000L)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("problem");
        assertThat(jdbc.queryForObject("select generation from budget_trust where tag = ?", Long.class, tag)).isEqualTo(2);
        service.refreshNotTrusted();
        assertThat(service.archiveProblemsGauge()).isEqualTo(1);
    }

    @Test
    @DisplayName("F4: the archived-evidence gauge counts archived records an attestation does not (or no longer) cover")
    void theArchivedUnincludedGaugeFollowsInclusion() {
        String k = key(null, MONTH_START);
        trust(2, "FENCED", Instant.now().minus(Duration.ofDays(3)));
        init(k, 2, 100_000);
        heldRecord(tag, k, 2, 70_000);
        archived.add(held.remove(0));
        BudgetEvidenceService service = evidence(true);
        service.refreshNotTrusted();
        assertThat(service.archivedUnincludedGauge()).isEqualTo(1);
        attestation(mock(AdminAuditor.class), true).attest(tag, 2L, "ev", Map.of(k, 170_000L));
        service.refreshNotTrusted();
        assertThat(service.archivedUnincludedGauge()).isZero();
    }
}
