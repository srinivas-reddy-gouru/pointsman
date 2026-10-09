package dev.pointsman.gateway.ratelimit.recovery;

import dev.pointsman.gateway.ratelimit.AbstractRedisStrategyTestAccess;
import dev.pointsman.gateway.ratelimit.BudgetTrustStore;
import dev.pointsman.gateway.ratelimit.LimitRuleEngine;
import dev.pointsman.gateway.ratelimit.ReservationManifest;
import dev.pointsman.gateway.redis.RedisScriptExecutor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v1 qualification Q02.04 (24 September 2026): a reservation whose reply was lost - the reserve script RAN, the
 * gateway saw a timeout - is resolved through its marker, exactly once, and only for a request the ledger shows
 * finished without reaching a provider. Real PostgreSQL (the manifest and the ledger) and real Redis 7 (the counter,
 * the epoch, the counter set, the marker). Every expected balance is the test's own arithmetic - never the code
 * under test's.
 */
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("reservation resolver (Q02.04): a lost reply is given back once; a missing reserve is tombstoned; the rest is kept")
class ReservationResolverTest extends AbstractRedisStrategyTestAccess {

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    static boolean migrated;
    static final long TTL = 3_600_000L;
    static final long HOLD = 900_000L;
    static final long BASE = 5_000_000L;
    JdbcTemplate jdbc;
    ReservationManifest manifest;
    BudgetTrustStore trust;
    String tag, counterA, counterB, epoch, counters;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        jdbc = new JdbcTemplate(ds);
        if (!migrated) {
            org.flywaydb.core.Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
            migrated = true;
        }
        ObjectProvider<JdbcTemplate> j = mock(ObjectProvider.class);
        when(j.getIfAvailable()).thenReturn(jdbc);
        ObjectProvider<org.springframework.transaction.PlatformTransactionManager> t = mock(ObjectProvider.class);
        when(t.getIfAvailable()).thenReturn(new DataSourceTransactionManager(ds));
        manifest = new ReservationManifest(true, j, t, new SimpleMeterRegistry(), "/var/lib/pointsman/journal", 35, false, TTL);
        // One container for the class: a row another test left (a young pending release) would become a candidate
        // of this test's pass once the delay elapses. Every row here is this class's own.
        jdbc.update("delete from counter_reservation where instance_id = 'test'");
        trust = mock(BudgetTrustStore.class);
        tag = UUID.randomUUID().toString();
        counterA = "{" + tag + "}:limitrule:" + UUID.randomUUID() + ":m2026-09";
        counterB = "{" + tag + "}:limitrule:" + UUID.randomUUID() + ":credential=x:m2026-09";
        epoch = "{" + tag + "}:budget:epoch";
        counters = "{" + tag + "}:budget:counters";
        liveEpoch(1);
        for (String c : List.of(counterA, counterB)) {
            raw.opsForValue().set(c, Long.toString(BASE));
            raw.expire(c, java.time.Duration.ofDays(20));
            raw.opsForSet().add(counters, c);
        }
    }

    private void liveEpoch(long generation) {
        raw.opsForHash().put(epoch, "generation", Long.toString(generation));
        raw.opsForHash().put(epoch, "redis_run_id", executor.serverRunId());
        raw.opsForHash().put(epoch, "seq", "0");
        raw.opsForHash().put(epoch, "active", "1");
    }

    private ReservationResolver resolver() {
        return resolver(new SimpleMeterRegistry());
    }

    @SuppressWarnings("unchecked")
    private ReservationResolver resolver(SimpleMeterRegistry meters) {
        ObjectProvider<JdbcTemplate> j = mock(ObjectProvider.class);
        when(j.getIfAvailable()).thenReturn(jdbc);
        ObjectProvider<RedisScriptExecutor> r = mock(ObjectProvider.class);
        when(r.getIfAvailable()).thenReturn(executor);
        ObjectProvider<BudgetTrustStore> tr = mock(ObjectProvider.class);
        when(tr.getIfAvailable()).thenReturn(trust);
        return new ReservationResolver(manifest, j, r, tr, meters, true, 1000, TTL, 50);
    }

    /** A manifest row in {@code state}, created {@code ageSeconds} ago. */
    private UUID row(UUID requestId, String counterKey, String state, long ageSeconds, long generation) {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into counter_reservation (counter_reservation_id, request_id, instance_id, generation, counter_key,"
                + " rule_id, bucket_id, period_start, period_end, reserved_micros, upper_bound_micros, state, created_at)"
                + " values (?, ?, 'test', ?, ?, ?, 'm2026-09', now() - interval '10 days', now() + interval '10 days', ?, ?, ?,"
                + " now() - (? * interval '1 second'))",
                id, requestId, generation, counterKey, UUID.randomUUID(), HOLD, HOLD, state, ageSeconds);
        return id;
    }

    /** The reserve ran and its reply was lost: the counters carry the hold and the marker records it. */
    private void heldMarker(UUID requestId, long generation, String... counterKeys) {
        String marker = LimitRuleEngine.reserveMarkerKey(tag, requestId);
        raw.opsForHash().put(marker, "state", "held");
        raw.opsForHash().put(marker, "gen", Long.toString(generation));
        raw.opsForHash().put(marker, "n", Integer.toString(counterKeys.length));
        for (int i = 0; i < counterKeys.length; i++) {
            raw.opsForHash().put(marker, "k" + (i + 1), counterKeys[i]);
            raw.opsForHash().put(marker, "a" + (i + 1), Long.toString(HOLD));
            raw.opsForValue().increment(counterKeys[i], HOLD);
        }
        raw.expire(marker, java.time.Duration.ofMillis(TTL));
    }

    /** The ledger: the request finished (refused before dispatch, as the budget gate records it). */
    private void refusedUsageRow(UUID requestId) {
        jdbc.update("insert into usage_events (created_at, request_id, status, error_type, origin, usage_provenance, cost_usd)"
                + " values (now(), ?, 503, 'budget_unverifiable', 'UPSTREAM', 'UNKNOWN', 0)", requestId);
    }

    private void dispatch(UUID requestId) {
        jdbc.update("insert into provider_dispatches (dispatch_id, request_id, sequence_no, rung_no, try_no, provider, model,"
                + " streaming, dispatched_at, outcome, usage_provenance) values (?, ?, 1, 1, 1, 'openai', 'gpt-load', false, now(), 'OBSERVED', 'OBSERVED')",
                UUID.randomUUID(), requestId);
    }

    private long value(String key) {
        return Long.parseLong(raw.opsForValue().get(key));
    }

    private String state(UUID id) {
        return jdbc.queryForObject("select state from counter_reservation where counter_reservation_id = ?", String.class, id);
    }

    private String applyStatus(UUID id) {
        return jdbc.queryForObject("select apply_status from counter_reservation where counter_reservation_id = ?", String.class, id);
    }

    private String markerState(UUID requestId) {
        Object s = raw.opsForHash().get(LimitRuleEngine.reserveMarkerKey(tag, requestId), "state");
        return s == null ? null : s.toString();
    }

    @Test
    @DisplayName("LOST REPLY, TWO CAPS: the held reservation is given back once on both counters; repeated passes change nothing")
    void aLostReplyIsGivenBackExactlyOnce() {
        UUID request = UUID.randomUUID();
        UUID a = row(request, counterA, "UNKNOWN", 60, 1);
        UUID b = row(request, counterB, "UNKNOWN", 60, 1);
        heldMarker(request, 1, counterA, counterB);
        refusedUsageRow(request);
        assertThat(value(counterA)).as("server-side witness: the lost reserve applied").isEqualTo(BASE + HOLD);

        ReservationResolver r = resolver();
        assertThat(r.pass().released()).isEqualTo(1);
        assertThat(value(counterA)).isEqualTo(BASE);
        assertThat(value(counterB)).isEqualTo(BASE);
        assertThat(state(a)).isEqualTo("RELEASED");
        assertThat(state(b)).isEqualTo("RELEASED");
        assertThat(markerState(request)).isEqualTo("released");

        for (int repeat = 0; repeat < 3; repeat++) {
            r.pass();
        }
        String again = executor.evalString(executor.stringScript("lua/reservation_release.lua"),
                List.of(LimitRuleEngine.reserveMarkerKey(tag, request), epoch, counters, counterA, counterB), "resolve", "1",
                Long.toString(TTL));
        assertThat(again).isEqualTo("already_released");
        assertThat(value(counterA)).as("released once, whatever repeats").isEqualTo(BASE);
        assertThat(value(counterB)).isEqualTo(BASE);
        verify(trust, never()).fence(eq(tag), anyLong(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("NEVER APPLIED: a missing marker inside the epoch is tombstoned, and a late-running reserve then writes nothing")
    void aReserveThatNeverRanIsTombstonedAndALateReserveCannotApply() {
        UUID request = UUID.randomUUID();
        UUID a = row(request, counterA, "UNKNOWN", 60, 1);
        refusedUsageRow(request);

        assertThat(resolver().pass().cancelled()).isEqualTo(1);
        assertThat(state(a)).isEqualTo("REFUSED");
        assertThat(markerState(request)).isEqualTo("cancelled");
        assertThat(value(counterA)).isEqualTo(BASE);

        // The reserve that timed out finally reaches Redis: it must refuse (RESOLVED) and write nothing.
        List<Long> late = executor.evalLongs(executor.listScript("lua/limit_rule_reserve.lua"),
                List.of(counterA, epoch, counters, LimitRuleEngine.reserveMarkerKey(tag, request)),
                "1000", "cost", "budget", Long.toString(HOLD), "100000000", "0", "86400000", "1", "1", "0", "-", "rsv",
                Long.toString(TTL));
        assertThat(late.get(0)).isEqualTo(-2L);
        assertThat(value(counterA)).as("the late reserve applied nothing").isEqualTo(BASE);
        assertThat(raw.opsForHash().get(epoch, "seq")).isEqualTo("0");
    }

    @Test
    @DisplayName("A REQUEST THAT REACHED A PROVIDER is never resolved here: its hold stays and the rows are marked for the operator")
    void aDispatchedRequestIsLeftForTheOperator() {
        UUID request = UUID.randomUUID();
        UUID a = row(request, counterA, "UNKNOWN", 60, 1);
        heldMarker(request, 1, counterA);
        refusedUsageRow(request);
        dispatch(request);

        assertThat(resolver().pass().unresolved()).isEqualTo(1);
        assertThat(value(counterA)).isEqualTo(BASE + HOLD);
        assertThat(state(a)).isEqualTo("UNKNOWN");
        assertThat(applyStatus(a)).isEqualTo("reserve_unresolved:dispatched");
        assertThat(markerState(request)).isEqualTo("held");
    }

    @Test
    @DisplayName("NO LEDGER ROW YET: a young request is waited for; an old one is left unresolved, never assumed")
    void aRequestWithoutATerminalRecordIsWaitedForThenLeft() {
        UUID young = UUID.randomUUID();
        UUID y = row(young, counterA, "UNKNOWN", 60, 1);
        UUID old = UUID.randomUUID();
        UUID o = row(old, counterB, "PREPARED", TTL / 1000, 1);

        ReservationResolver.Report report = resolver().pass();
        assertThat(report.waiting()).isEqualTo(1);
        assertThat(report.unresolved()).isEqualTo(1);
        assertThat(state(y)).isEqualTo("UNKNOWN");
        assertThat(applyStatus(y)).isNull();
        assertThat(applyStatus(o)).isEqualTo("reserve_unresolved:no_terminal_record");
        assertThat(value(counterA)).isEqualTo(BASE);
        assertThat(value(counterB)).isEqualTo(BASE);
    }

    @Test
    @DisplayName("PAST HALF THE MARKER'S LIFETIME a missing marker is missing evidence: the hold is kept, not tombstoned")
    void anOldMissingMarkerIsNotReadAsNeverApplied() {
        UUID request = UUID.randomUUID();
        UUID a = row(request, counterA, "UNKNOWN", TTL / 1000, 1);
        raw.opsForValue().increment(counterA, HOLD);   // the reserve applied; its marker has since expired
        refusedUsageRow(request);

        assertThat(resolver().pass().unresolved()).isEqualTo(1);
        assertThat(applyStatus(a)).isEqualTo("reserve_unresolved:marker_expired");
        assertThat(markerState(request)).isNull();
        assertThat(value(counterA)).isEqualTo(BASE + HOLD);
    }

    @Test
    @DisplayName("A CHANGED GENERATION: the counter belongs to a recovery now - nothing written, the rows kept")
    void aGenerationChangeLeavesTheReservationToRecovery() {
        UUID request = UUID.randomUUID();
        UUID a = row(request, counterA, "UNKNOWN", 60, 1);
        heldMarker(request, 1, counterA);
        refusedUsageRow(request);
        liveEpoch(2);   // an attestation moved the tag on

        assertThat(resolver().pass().unresolved()).isEqualTo(1);
        assertThat(applyStatus(a)).isEqualTo("reserve_unresolved:generation_mismatch");
        assertThat(value(counterA)).isEqualTo(BASE + HOLD);
        verify(trust, never()).fence(eq(tag), anyLong(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("COUNTERS THAT DISAGREE with the marker: nothing written, never clamped, the tag fenced")
    void aCounterBelowTheHoldIsNeverClampedAndFencesTheTag() {
        UUID request = UUID.randomUUID();
        UUID a = row(request, counterA, "UNKNOWN", 60, 1);
        heldMarker(request, 1, counterA);
        refusedUsageRow(request);
        raw.opsForValue().set(counterA, "100");   // spend the counter should carry is missing

        assertThat(resolver().pass().unresolved()).isEqualTo(1);
        assertThat(applyStatus(a)).isEqualTo("reserve_unresolved:result_negative");
        assertThat(value(counterA)).isEqualTo(100);
        assertThat(markerState(request)).isEqualTo("held");
        verify(trust).fence(eq(tag), eq(1L), eq(BudgetTrustStore.FenceReason.RECONCILE_PRESERVED));
    }

    @Test
    @DisplayName("THE GAUGE counts an unresolved row until an attestation supersedes its generation, then the alert resolves")
    void anUnresolvedRowStopsCountingOnceAnAttestationSupersedesItsGeneration() {
        UUID request = UUID.randomUUID();
        UUID a = row(request, counterA, "UNKNOWN", 60, 1);
        heldMarker(request, 1, counterA);
        refusedUsageRow(request);
        dispatch(request);
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        ReservationResolver r = resolver(meters);

        r.pass();
        assertThat(applyStatus(a)).isEqualTo("reserve_unresolved:dispatched");
        assertThat(meters.get("pointsman.budget.reservation.unresolved").gauge().value()).as("no trust row: counted").isEqualTo(1.0);
        jdbc.update("insert into budget_trust (tag, generation, state, trusted_at) values (?, 1, 'FENCED', now())", tag);
        r.pass();
        assertThat(meters.get("pointsman.budget.reservation.unresolved").gauge().value()).as("its own generation: counted")
                .isEqualTo(1.0);
        jdbc.update("update budget_trust set generation = 2, state = 'TRUSTED' where tag = ?", tag);   // attested
        r.pass();
        assertThat(meters.get("pointsman.budget.reservation.unresolved").gauge().value()).as("superseded: resolved").isZero();
        assertThat(applyStatus(a)).as("the row is kept as it was").isEqualTo("reserve_unresolved:dispatched");
        assertThat(value(counterA)).isEqualTo(BASE + HOLD);
        jdbc.update("delete from budget_trust where tag = ?", tag);
    }

    // ── v1 qualification gate 2 pause drill (25 September 2026): a live release whose store call failed ────────────

    /** Rows the live release path marked RELEASED - its durable intent - {@code ageSeconds} ago, before its store call. */
    private UUID pendingRelease(UUID requestId, String counterKey, long ageSeconds) {
        UUID id = row(requestId, counterKey, "RELEASED", ageSeconds, 1);
        jdbc.update("update counter_reservation set apply_status = 'release_pending', updated_at = now() - (? * interval '1 second')"
                + " where counter_reservation_id = ?", ageSeconds, id);
        return id;
    }

    @Test
    @DisplayName("A RELEASE WHOSE STORE CALL FAILED is finished from its durable intent, once, on both counters")
    void aReleaseWhoseStoreCallFailedIsFinishedFromItsIntent() {
        UUID request = UUID.randomUUID();
        UUID a = pendingRelease(request, counterA, 60);
        UUID b = pendingRelease(request, counterB, 60);
        heldMarker(request, 1, counterA, counterB);   // the reserve's hold, still on both counters

        ReservationResolver r = resolver();
        assertThat(r.pass().released()).isEqualTo(1);
        assertThat(value(counterA)).isEqualTo(BASE);
        assertThat(value(counterB)).isEqualTo(BASE);
        assertThat(state(a)).isEqualTo("RELEASED");
        assertThat(applyStatus(a)).isEqualTo("released");
        assertThat(applyStatus(b)).isEqualTo("released");
        assertThat(markerState(request)).isEqualTo("released");
        for (int repeat = 0; repeat < 3; repeat++) r.pass();
        assertThat(value(counterA)).as("released once, whatever repeats").isEqualTo(BASE);
        assertThat(value(counterB)).isEqualTo(BASE);
        verify(trust, never()).fence(eq(tag), anyLong(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("A RELEASE STILL IN FLIGHT is not raced; one whose marker expired keeps its hold and is marked, never guessed")
    void aYoungPendingReleaseIsLeftAloneAndAnExpiredMarkerIsNotGuessed() {
        UUID young = UUID.randomUUID();
        UUID y = pendingRelease(young, counterA, 0);
        heldMarker(young, 1, counterA);
        UUID old = UUID.randomUUID();
        UUID o = pendingRelease(old, counterB, 120);
        raw.opsForValue().increment(counterB, HOLD);   // the hold is on the counter; its marker has expired

        ReservationResolver.Report report = resolver().pass();
        assertThat(report.released()).isZero();
        assertThat(applyStatus(y)).isEqualTo("release_pending");
        assertThat(value(counterA)).isEqualTo(BASE + HOLD);
        assertThat(applyStatus(o)).isEqualTo("reserve_unresolved:marker_expired");
        assertThat(value(counterB)).isEqualTo(BASE + HOLD);
    }
}
