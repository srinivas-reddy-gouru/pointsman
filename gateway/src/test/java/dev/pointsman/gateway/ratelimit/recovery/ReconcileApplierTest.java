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
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Slice S4a: the apply THROUGH THE REAL CALLER, against a real PostgreSQL (the manifest's tables) and a real Redis 7
 * (the counter, the epoch, the counters set, the markers). Every operation here is created by the test as an OWED
 * row - the gateway writes none yet (S4b) - and the gate is on only inside these tests.
 */
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("reconcile applier (S4a): claim, apply once, record; preserve and fence what cannot be applied; never a LEGACY row")
class ReconcileApplierTest extends AbstractRedisStrategyTestAccess {

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    static boolean migrated;
    static final long LIFETIME = 3_600_000L;
    static final long BUCKET = 900_000L;
    JdbcTemplate jdbc;
    ReservationManifest manifest;
    BudgetTrustStore trust;
    SimpleMeterRegistry meters;
    String tag, counter, epoch, counters;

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
        meters = new SimpleMeterRegistry();
        manifest = new ReservationManifest(true, j, t, meters, "/var/lib/pointsman/journal", 35, false, 3_600_000L);
        trust = mock(BudgetTrustStore.class);
        tag = UUID.randomUUID().toString();
        counter = "{" + tag + "}:limitrule:" + UUID.randomUUID() + ":2026-09";
        epoch = "{" + tag + "}:budget:epoch";
        counters = "{" + tag + "}:budget:counters";
        jdbc.update("insert into budget_trust (tag, generation, state, max_durable_seq, trusted_at) values (?, 1, 'TRUSTED', 0, now()) on conflict do nothing", tag);
        liveEpoch(1);
        raw.opsForValue().set(counter, "1000000");
        raw.expire(counter, java.time.Duration.ofDays(20));
        raw.opsForSet().add(counters, counter);
    }

    private void liveEpoch(long generation) {
        raw.opsForHash().put(epoch, "generation", Long.toString(generation));
        raw.opsForHash().put(epoch, "redis_run_id", executor.serverRunId());
        raw.opsForHash().put(epoch, "seq", "0");
        raw.opsForHash().put(epoch, "active", "1");
    }

    private ReconcileApplier applier(RedisScriptExecutor redis, int maxAttempts) {
        return applierWith(redis, maxAttempts, true);
    }

    @SuppressWarnings("unchecked")
    private ReconcileApplier applierWith(RedisScriptExecutor redis, int maxAttempts, boolean gate) {
        ObjectProvider<JdbcTemplate> j = mock(ObjectProvider.class);
        when(j.getIfAvailable()).thenReturn(jdbc);
        ObjectProvider<RedisScriptExecutor> r = mock(ObjectProvider.class);
        when(r.getIfAvailable()).thenReturn(redis);
        ObjectProvider<BudgetTrustStore> tr = mock(ObjectProvider.class);
        when(tr.getIfAvailable()).thenReturn(trust);
        return new ReconcileApplier(manifest, j, r, tr, new SimpleMeterRegistry(), gate, LIFETIME, maxAttempts, 1000, 100);
    }

    private long serverNowMs() {
        Long ms = raw.execute((org.springframework.data.redis.core.RedisCallback<Long>) c -> c.serverCommands().time());
        return ms == null ? 0 : ms;
    }

    /** One OWED operation on {@code counterKey}: the test is the gateway that S4b will be. */
    private UUID owed(String counterKey, long deltaMicros, long createdMs, long generation) {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into counter_reservation (counter_reservation_id, request_id, instance_id, generation, counter_key, rule_id,"
                + " bucket_id, period_start, period_end, reserved_micros, upper_bound_micros, state, settled_micros, apply_state,"
                + " apply_delta_micros, op_created_ms, op_lifetime_ms, op_bucket_ms)"
                + " values (?, ?, 'test', ?, ?, ?, '2026-09', now() - interval '1 day', now() + interval '1 day', 1000000, 1000000,"
                + " 'SETTLED', 35, 'OWED', ?, ?, ?, ?)",
                id, UUID.randomUUID(), generation, counterKey, UUID.randomUUID(), deltaMicros, createdMs, LIFETIME, BUCKET);
        return id;
    }

    private UUID owed() {
        return owed(counter, -999_965, serverNowMs(), 1);
    }

    private String applyState(UUID id) {
        return jdbc.queryForObject("select apply_state from counter_reservation where counter_reservation_id = ?", String.class, id);
    }

    private String applyStatus(UUID id) {
        return jdbc.queryForObject("select apply_status from counter_reservation where counter_reservation_id = ?", String.class, id);
    }

    private long counterValue(String key) {
        return Long.parseLong(raw.opsForValue().get(key));
    }

    private long seq() {
        return Long.parseLong((String) raw.opsForHash().get(epoch, "seq"));
    }

    private boolean marked(UUID id, long createdMs, String counterKey) {
        return Boolean.TRUE.equals(raw.opsForSet().isMember(counterKey + ":applied:" + (createdMs / BUCKET), id + ":g1"));
    }

    private long horizonMs(UUID id) {
        Timestamp end = jdbc.queryForObject("select period_end from counter_reservation where counter_reservation_id = ?", Timestamp.class, id);
        return end.getTime() + LimitRuleEngine.BUCKET_GRACE_MILLIS;
    }

    @Test
    void appliesAnOwedOperationOnceRecordsItAdvancesTheSequenceAndAssertsTheAbsoluteHorizon() {
        long created = serverNowMs();
        UUID id = owed(counter, -999_965, created, 1);
        ReconcileApplier.PassReport report = applier(executor, 3).pass();
        assertThat(report.applied()).isEqualTo(1);
        assertThat(counterValue(counter)).isEqualTo(35);
        assertThat(marked(id, created, counter)).isTrue();
        assertThat(seq()).isEqualTo(1);
        assertThat(applyState(id)).isEqualTo("APPLIED");
        assertThat(applyStatus(id)).isEqualTo("applied");
        long expiresAt = System.currentTimeMillis() + raw.getExpire(counter, java.util.concurrent.TimeUnit.MILLISECONDS);
        assertThat(Math.abs(expiresAt - horizonMs(id))).as("the counter's expiry is the absolute horizon, not 20 days").isLessThan(5_000);
        verify(trust, never()).fence(any(), anyLong(), any());
    }

    @Test
    void anExpiredCounterHorizonPreservesAPositiveAdjustmentWithoutRecreatingTheCounter() {
        assertExpiredHorizonIsPreserved(35);
    }

    @Test
    void anExpiredCounterHorizonPreservesARefundWithoutCreatingANegativeCounter() {
        assertExpiredHorizonIsPreserved(-999_965);
    }

    private void assertExpiredHorizonIsPreserved(long delta) {
        long created = serverNowMs();
        UUID id = owed(counter, delta, created, 1);
        // A retained/restored counter outlives its original period, but the freshly settled
        // operation is still inside its dedupe lifetime. These are different horizons.
        jdbc.update("update counter_reservation set period_end = ? where counter_reservation_id = ?",
                new Timestamp(created - LimitRuleEngine.BUCKET_GRACE_MILLIS - 10_000), id);
        long ttlBefore = raw.getExpire(counter, java.util.concurrent.TimeUnit.MILLISECONDS);
        ReconcileApplier.PassReport report = applier(executor, 3).pass();
        assertThat(report.preserved()).isEqualTo(1);
        assertThat(applyStatus(id)).isEqualTo("counter_horizon_elapsed");
        assertThat(counterValue(counter)).isEqualTo(1_000_000);
        assertThat(raw.getExpire(counter, java.util.concurrent.TimeUnit.MILLISECONDS))
                .isPositive().isLessThanOrEqualTo(ttlBefore);
        assertThat(seq()).isZero();
        assertThat(marked(id, created, counter)).isFalse();
        verify(trust).invalidate(tag);
    }

    @Test
    void aLostAcknowledgementReplaysAsADuplicateAndAdvancesNothing() {
        long created = serverNowMs();
        UUID id = owed(counter, -999_965, created, 1);
        // The apply ran and its reply was lost: the row is still OWED, the marker and the value are in place.
        ReconcileApplier first = applier(executor, 3);
        assertThat(first.pass().applied()).isEqualTo(1);
        jdbc.update("update counter_reservation set apply_state = 'OWED', apply_status = null where counter_reservation_id = ?", id);
        assertThat(applier(executor, 3).pass().applied()).isEqualTo(1);
        assertThat(applyStatus(id)).isEqualTo("duplicate");
        assertThat(counterValue(counter)).as("touched once").isEqualTo(35);
        assertThat(seq()).as("a duplicate never advances the sequence").isEqualTo(1);
    }

    /** v1 qualification Q02.06 (24 September 2026): replay repeated, not once - every repeat of a lost acknowledgement
     *  answers duplicate, the value and the sequence never move again. */
    @Test
    void aLostAcknowledgementReplayedRepeatedlyNeverAppliesTwice() {
        UUID id = owed(counter, -999_965, serverNowMs(), 1);
        assertThat(applier(executor, 3).pass().applied()).isEqualTo(1);
        for (int replay = 1; replay <= 3; replay++) {
            jdbc.update("update counter_reservation set apply_state = 'OWED', apply_status = null where counter_reservation_id = ?", id);
            assertThat(applier(executor, 3).pass().applied()).as("replay " + replay).isEqualTo(1);
            assertThat(applyStatus(id)).as("replay " + replay).isEqualTo("duplicate");
            assertThat(counterValue(counter)).as("replay " + replay + ": touched once").isEqualTo(35);
            assertThat(seq()).as("replay " + replay).isEqualTo(1);
        }
    }

    @Test
    void concurrentWorkersSplitTheWorkAndApplyEveryOperationExactlyOnce() throws Exception {
        List<String> keys = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String key = "{" + tag + "}:limitrule:" + UUID.randomUUID() + ":2026-09";
            raw.opsForValue().set(key, "1000000");
            raw.opsForSet().add(counters, key);
            owed(key, -999_965, serverNowMs(), 1);
            keys.add(key);
        }
        ReconcileApplier a = applierWith(executor, 3, true);
        ReconcileApplier b = applierWith(executor, 3, true);
        Thread ta = new Thread(() -> { for (int i = 0; i < 5; i++) a.pass(); });
        Thread tb = new Thread(() -> { for (int i = 0; i < 5; i++) b.pass(); });
        ta.start(); tb.start(); ta.join(30_000); tb.join(30_000);
        for (String key : keys) assertThat(counterValue(key)).as(key).isEqualTo(35);
        assertThat(jdbc.queryForObject("select count(*) from counter_reservation where counter_key like ? and apply_state = 'APPLIED'", Long.class, "{" + tag + "}%")).isEqualTo(20);
        assertThat(seq()).isEqualTo(20);
    }

    @Test
    void aStaleClaimOfADeadWorkerIsReclaimedAfterItsLeaseAndAppliedOnce() {
        UUID id = owed();
        jdbc.update("update counter_reservation set apply_state = 'APPLYING', apply_owner = 'dead-worker', apply_claimed_at = now() - interval '1 hour'"
                + " where counter_reservation_id = ?", id);
        assertThat(applier(executor, 3).pass().applied()).isEqualTo(1);
        assertThat(counterValue(counter)).isEqualTo(35);
        assertThat(applyState(id)).isEqualTo("APPLIED");
    }

    @Test
    void aCrashAfterTheRedisApplyAndBeforeTheRowUpdateLandsAppliedOnceThroughDuplicate() {
        long created = serverNowMs();
        UUID id = owed(counter, -999_965, created, 1);
        // The dead worker applied to Redis, then died before recording: marker and value present, the row APPLYING and stale.
        executor.evalString(executor.stringScript("lua/reconcile_delta.lua"),
                List.of(counter, counter + ":applied:" + (created / BUCKET), epoch, counters),
                id + ":g1", "-999965", "1", Long.toString(LIFETIME), Long.toString(created), Long.toString(BUCKET), Long.toString(horizonMs(id)));
        assertThat(counterValue(counter)).isEqualTo(35);
        jdbc.update("update counter_reservation set apply_state = 'APPLYING', apply_owner = 'dead-worker', apply_claimed_at = now() - interval '1 hour'"
                + " where counter_reservation_id = ?", id);
        assertThat(applier(executor, 3).pass().applied()).isEqualTo(1);
        assertThat(applyStatus(id)).isEqualTo("duplicate");
        assertThat(counterValue(counter)).isEqualTo(35);
        assertThat(seq()).isEqualTo(1);
    }

    @Test
    void aDatabaseAcknowledgementFailureAfterTheApplyIsResolvedByTheNextClaimAsADuplicate() {
        UUID id = owed();
        jdbc.execute("alter table counter_reservation add constraint s4_no_applied check (apply_state <> 'APPLIED') not valid");
        try {
            assertThatThrownBy(() -> applier(executor, 3).pass()).isInstanceOf(org.springframework.dao.DataAccessException.class);
        } finally {
            jdbc.execute("alter table counter_reservation drop constraint s4_no_applied");
        }
        assertThat(counterValue(counter)).as("Redis applied it before the acknowledgement failed").isEqualTo(35);
        assertThat(applyState(id)).isEqualTo("APPLYING");
        jdbc.update("update counter_reservation set apply_claimed_at = now() - interval '1 hour' where counter_reservation_id = ?", id);
        assertThat(applier(executor, 3).pass().applied()).isEqualTo(1);
        assertThat(applyStatus(id)).isEqualTo("duplicate");
        assertThat(counterValue(counter)).isEqualTo(35);
    }

    /** v1 qualification Q02.13 (25 September 2026): a settlement of the period that just ENDED, applied after the next
     *  period's counter exists, lands on its own period's counter (inside that counter's grace) and never on the new one;
     *  repeated, it changes nothing. */
    @Test
    void aLateSettlementOfTheEndedPeriodTouchesOnlyThatPeriodsCounterAndRepeatsChangeNothing() {
        String ended = "{" + tag + "}:limitrule:" + UUID.randomUUID() + ":2026-08";
        String current = ended.replace(":2026-08", ":2026-09");
        for (String k : List.of(ended, current)) {
            raw.opsForValue().set(k, "1000000");
            raw.expire(k, java.time.Duration.ofDays(20));
            raw.opsForSet().add(counters, k);
        }
        long created = serverNowMs();
        UUID id = owed(ended, -2430, created, 1);
        jdbc.update("update counter_reservation set bucket_id = '2026-08', period_start = now() - interval '31 days',"
                + " period_end = now() - interval '1 day' where counter_reservation_id = ?", id);
        ReconcileApplier applier = applier(executor, 3);
        assertThat(applier.pass().applied()).isEqualTo(1);
        assertThat(counterValue(ended)).as("the ended period's counter, inside its grace").isEqualTo(1_000_000 - 2430);
        assertThat(counterValue(current)).as("the new period is never touched by the old period's settlement").isEqualTo(1_000_000);
        for (int repeat = 0; repeat < 2; repeat++) {
            jdbc.update("update counter_reservation set apply_state = 'OWED', apply_status = null where counter_reservation_id = ?", id);
            assertThat(applier.pass().applied()).isEqualTo(1);
            assertThat(applyStatus(id)).isEqualTo("duplicate");
        }
        assertThat(counterValue(ended)).isEqualTo(1_000_000 - 2430);
        assertThat(counterValue(current)).isEqualTo(1_000_000);
        verify(trust, never()).fence(any(), anyLong(), any());
    }

    /** v1 qualification Q02.07 (25 September 2026): one request's two cost rules, the first applies and the second's
     *  counter is refused (a WRONGTYPE key). Each operation has its own state: the first is APPLIED once, the second is
     *  PRESERVED with the tag fenced - never abandoned - and further passes neither repeat the first nor touch the second. */
    @Test
    void oneOfTwoCostRulesAppliesAndTheOtherIsPreservedIndependentlyWithoutRepeatingTheFirst() {
        String broken = "{" + tag + "}:limitrule:" + UUID.randomUUID() + ":2026-09";
        raw.opsForHash().put(broken, "not", "a counter");
        raw.opsForSet().add(counters, broken);
        long created = serverNowMs();
        UUID request = UUID.randomUUID();
        UUID first = owed(counter, -2430, created, 1);
        UUID second = owed(broken, -2430, created, 1);
        jdbc.update("update counter_reservation set request_id = ? where counter_reservation_id in (?, ?)", request, first, second);

        ReconcileApplier applier = applier(executor, 3);
        ReconcileApplier.PassReport report = applier.pass();
        assertThat(report.applied()).isEqualTo(1);
        assertThat(report.preserved()).isEqualTo(1);
        assertThat(applyState(first)).isEqualTo("APPLIED");
        assertThat(applyState(second)).isEqualTo("PRESERVED");
        assertThat(applyStatus(second)).isEqualTo("counter_wrongtype");
        assertThat(counterValue(counter)).isEqualTo(1_000_000 - 2430);
        verify(trust).invalidate(tag);
        for (int repeat = 0; repeat < 2; repeat++) {
            assertThat(applier.pass().claimed()).as("nothing is claimed again").isZero();
        }
        assertThat(counterValue(counter)).as("the first is never repeated").isEqualTo(1_000_000 - 2430);
        assertThat(raw.opsForHash().entries(broken)).as("the second's key is untouched").containsOnlyKeys("not");
        assertThat(jdbc.queryForObject("select state from budget_trust where tag = ?", String.class, tag)).isEqualTo("FENCED");
    }

    /** v1 qualification gate 2 (25 September 2026): a POSITIVE owed delta - the actual above the estimate - is applied
     *  once through the shipped script, and repeats are duplicates (every drill so far applied only negative deltas). */
    @Test
    void aPositiveDeltaIsAppliedOnceAndRepeatsAreDuplicates() {
        UUID id = owed(counter, 35, serverNowMs(), 1);
        ReconcileApplier applier = applier(executor, 3);
        assertThat(applier.pass().applied()).isEqualTo(1);
        assertThat(counterValue(counter)).isEqualTo(1_000_035);
        for (int repeat = 0; repeat < 2; repeat++) {
            jdbc.update("update counter_reservation set apply_state = 'OWED', apply_status = null where counter_reservation_id = ?", id);
            assertThat(applier.pass().applied()).isEqualTo(1);
            assertThat(applyStatus(id)).isEqualTo("duplicate");
        }
        assertThat(counterValue(counter)).isEqualTo(1_000_035);
    }

    /** v1 qualification gate 2 (25 September 2026): the integer boundary. The script's domain is |value| <= 10^15 (exact
     *  in a Lua double); a result exactly at the edge applies, one past it is refused before any write and PRESERVED -
     *  never wrapped, rounded or clamped - and a delta outside the domain is refused the same way. */
    @Test
    void theIntegerDomainEdgeAppliesAndOnePastItIsRefusedNeverRounded() {
        long domain = 1_000_000_000_000_000L;
        raw.opsForValue().set(counter, Long.toString(domain - 5));
        UUID atEdge = owed(counter, 5, serverNowMs(), 1);
        assertThat(applier(executor, 3).pass().applied()).isEqualTo(1);
        assertThat(applyStatus(atEdge)).isEqualTo("applied");
        assertThat(raw.opsForValue().get(counter)).isEqualTo(Long.toString(domain));

        UUID past = owed(counter, 1, serverNowMs(), 1);
        assertThat(applier(executor, 3).pass().preserved()).isEqualTo(1);
        assertThat(applyStatus(past)).isEqualTo("result_out_of_domain");
        assertThat(raw.opsForValue().get(counter)).as("untouched").isEqualTo(Long.toString(domain));

        raw.opsForValue().set(counter, "1000");
        UUID hugeDelta = owed(counter, -(domain + 1), serverNowMs(), 1);
        assertThat(applier(executor, 3).pass().preserved()).isEqualTo(1);
        assertThat(applyStatus(hugeDelta)).isEqualTo("delta_out_of_domain");
        assertThat(raw.opsForValue().get(counter)).isEqualTo("1000");
    }

    @Test
    void anOperationPastItsRecordedLifetimeIsPreservedAndTheTagFenced() {
        UUID id = owed(counter, -999_965, serverNowMs() - 2 * LIFETIME, 1);
        assertThat(applier(executor, 3).pass().preserved()).isEqualTo(1);
        assertThat(applyState(id)).isEqualTo("PRESERVED");
        assertThat(applyStatus(id)).isEqualTo("too_late");
        assertThat(counterValue(counter)).isEqualTo(1_000_000);
        verify(trust).invalidate(tag);
    }

    @Test
    void anotherGenerationsEpochARunIdOfAnotherProcessAndACounterTheFenceDoesNotKnowAreEachPreserved() {
        UUID gen = owed();
        liveEpoch(2);
        assertThat(applier(executor, 3).pass().preserved()).isEqualTo(1);
        assertThat(applyStatus(gen)).isEqualTo("generation_mismatch");
        liveEpoch(1);
        raw.opsForHash().put(epoch, "redis_run_id", "deadbeef");
        UUID run = owed();
        assertThat(applier(executor, 3).pass().preserved()).isEqualTo(1);
        assertThat(applyStatus(run)).isEqualTo("run_id_mismatch");
        liveEpoch(1);
        raw.opsForSet().remove(counters, counter);
        UUID member = owed();
        assertThat(applier(executor, 3).pass().preserved()).isEqualTo(1);
        assertThat(applyStatus(member)).isEqualTo("counter_not_member");
        assertThat(counterValue(counter)).as("none of them touched the counter").isEqualTo(1_000_000);
        assertThat(seq()).isZero();
    }

    @Test
    void aNegativeResultIsRefusedBeforeAnyMutationNeverClamped() {
        UUID id = owed(counter, -2_000_000, serverNowMs(), 1);
        assertThat(applier(executor, 3).pass().preserved()).isEqualTo(1);
        assertThat(applyStatus(id)).isEqualTo("result_negative");
        assertThat(counterValue(counter)).isEqualTo(1_000_000);
        assertThat(seq()).isZero();
        assertThat(raw.keys(counter + ":applied:*")).isEmpty();
    }

    /** An ACL user allowed everything but one command, and an executor that speaks as that user. */
    private RedisScriptExecutor as(String denied) {
        String user = "no" + denied.toLowerCase(java.util.Locale.ROOT) + "-" + UUID.randomUUID().toString().substring(0, 8);
        raw.execute((org.springframework.data.redis.core.RedisCallback<Object>) c -> c.execute("ACL",
                "SETUSER".getBytes(), user.getBytes(), "on".getBytes(), ">pw".getBytes(), "allkeys".getBytes(),
                "allcommands".getBytes(), ("-" + denied).getBytes()));
        RedisStandaloneConfiguration conf = new RedisStandaloneConfiguration(host(), port());
        conf.setUsername(user);
        conf.setPassword("pw");
        LettuceConnectionFactory f = new LettuceConnectionFactory(conf);
        f.afterPropertiesSet();
        f.start();
        return new RedisScriptExecutor(f);
    }

    @Test
    void aCommandDeniedAtEachMutationBoundaryLeavesTheValueUntouchedAndTheReplayAppliesOnce() {
        String[][] cases = {{"SADD", "marker_failed:"}, {"PEXPIRE", "expire_failed:"}, {"HINCRBY", "seq_failed:"},
                {"PEXPIREAT", "horizon_failed:"}, {"INCRBY", "apply_probe_failed:"}};
        for (String[] c : cases) {
            String key = "{" + tag + "}:limitrule:" + UUID.randomUUID() + ":2026-09";
            raw.opsForValue().set(key, "1000000");
            raw.opsForSet().add(counters, key);
            long created = serverNowMs();
            UUID id = owed(key, -999_965, created, 1);
            long seqBefore = seq();
            ReconcileApplier.PassReport denied = applier(as(c[0]), 3).pass();
            assertThat(denied.retried()).as(c[0] + " denied is retried").isEqualTo(1);
            assertThat(applyStatus(id)).as(c[0]).startsWith(c[1]);
            assertThat(applyState(id)).isEqualTo("OWED");
            assertThat(counterValue(key)).as(c[0] + ": the value is never touched before its turn").isEqualTo(1_000_000);
            assertThat(marked(id, created, key)).as(c[0] + ": the marker is removed with the failure").isFalse();
            if (c[0].equals("PEXPIREAT")) {
                assertThat(seq()).as("the one documented gap: the sequence advanced, the value did not").isEqualTo(seqBefore + 1);
            } else {
                assertThat(seq()).as(c[0] + ": nothing advanced").isEqualTo(seqBefore);
            }
            assertThat(applier(executor, 3).pass().applied()).as(c[0] + ": the replay applies once").isEqualTo(1);
            assertThat(counterValue(key)).isEqualTo(35);
            assertThat(marked(id, created, key)).isTrue();
        }
        verify(trust, never()).fence(any(), anyLong(), any());
    }

    @Test
    void transientFailuresExhaustTheAttemptsAndArePreservedWithTheTagFenced() {
        UUID id = owed();
        ReconcileApplier restricted = applier(as("SADD"), 2);
        assertThat(restricted.pass().retried()).isEqualTo(1);
        assertThat(restricted.pass().preserved()).isEqualTo(1);
        assertThat(applyState(id)).isEqualTo("PRESERVED");
        assertThat(counterValue(counter)).isEqualTo(1_000_000);
        verify(trust).invalidate(tag);
    }

    @Test
    void legacyRowsAreNeverClaimedAndClassificationMarksUnresolvedOnesWithoutMakingThemOwed() {
        UUID applied = owed();
        UUID unknown = owed();
        UUID fenced = owed();
        jdbc.update("update counter_reservation set apply_state = 'LEGACY_APPLIED' where counter_reservation_id = ?", applied);
        jdbc.update("update counter_reservation set apply_state = 'LEGACY_UNKNOWN' where counter_reservation_id = ?", unknown);
        jdbc.update("update counter_reservation set apply_state = 'LEGACY_FENCED' where counter_reservation_id = ?", fenced);
        ReconcileApplier applier = applier(executor, 3);
        assertThat(applier.pass().claimed()).as("a LEGACY row is never an operation").isZero();
        assertThat(counterValue(counter)).isEqualTo(1_000_000);
        java.util.Map<String, Long> census = applier.classify();
        assertThat(census).containsEntry("LEGACY_APPLIED", 1L).containsEntry("LEGACY_UNKNOWN", 1L).containsEntry("LEGACY_FENCED", 1L);
        assertThat(applyState(unknown)).as("classification never turns legacy work into OWED").isEqualTo("LEGACY_UNKNOWN");
        assertThat(applyStatus(unknown)).isEqualTo("legacy_unresolved");
        assertThat(applyStatus(applied)).isNull();
        assertThat(applier.pass().claimed()).isZero();
    }

    @Test
    void theGateIsOffByDefaultAndAClusterEndpointIsRefusedWhenItIsOn() {
        assertThat(applierWith(executor, 3, false).active()).isFalse();
        RedisScriptExecutor cluster = mock(RedisScriptExecutor.class);
        when(cluster.clusterMode()).thenReturn(true);
        assertThatThrownBy(() -> applierWith(cluster, 3, true)).isInstanceOf(IllegalStateException.class).hasMessageContaining("Redis Cluster");
        assertThat(applierWith(executor, 3, true).active()).isTrue();
    }

    @Test
    void theHorizonIsReassertedWhateverExpiryTheCounterHad() {
        for (java.time.Duration had : new java.time.Duration[] {null, java.time.Duration.ofDays(40), java.time.Duration.ofMinutes(1)}) {
            String key = "{" + tag + "}:limitrule:" + UUID.randomUUID() + ":2026-09";
            raw.opsForValue().set(key, "1000000");
            if (had != null) raw.expire(key, had);
            raw.opsForSet().add(counters, key);
            UUID id = owed(key, -999_965, serverNowMs(), 1);
            assertThat(applier(executor, 3).pass().applied()).isEqualTo(1);
            long expiresAt = System.currentTimeMillis() + raw.getExpire(key, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertThat(Math.abs(expiresAt - horizonMs(id))).as("had " + had).isLessThan(5_000);
        }
    }

    /** Slice S4b end to end: the settlement transaction writes the OWED row (a DEFERRED counter delivered through the
     *  manifest, as the gateway does with transaction-first on), and the applier applies exactly that row. */
    @Test
    @SuppressWarnings("unchecked")
    void anOwedRowWrittenByTheSettlementTransactionIsAppliedByTheApplier() {
        ObjectProvider<JdbcTemplate> j = mock(ObjectProvider.class);
        when(j.getIfAvailable()).thenReturn(jdbc);
        ObjectProvider<org.springframework.transaction.PlatformTransactionManager> t = mock(ObjectProvider.class);
        when(t.getIfAvailable()).thenReturn(new DataSourceTransactionManager(new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())));
        ReservationManifest first = new ReservationManifest(true, j, t, new SimpleMeterRegistry(), "/var/lib/pointsman/journal", 35, true, LIFETIME);
        UUID request = UUID.randomUUID();
        List<ReservationManifest.Entry> entries = List.of(new ReservationManifest.Entry(UUID.randomUUID(), counter, UUID.randomUUID(), "2026-09",
                Instant.now().minusSeconds(3600), Instant.now().plusSeconds(86_400), 1_000_000, 1_000_000, 1));
        List<UUID> ids = first.prepare(request, tag, entries);
        first.transition(ids, ReservationManifest.Transition.ADMITTED, 1);
        dev.pointsman.gateway.tenancy.UsageEventRepository ledger = mock(dev.pointsman.gateway.tenancy.UsageEventRepository.class);
        when(ledger.existsByEventId(any())).thenReturn(true);   // the row is not this test's subject
        dev.pointsman.gateway.tenancy.SettlementReservation block = dev.pointsman.gateway.tenancy.SettlementTestEvents.reservation(tag, 1,
                dev.pointsman.gateway.tenancy.SettlementTestEvents.counter(ids.get(0), counter, "2026-09", 1_000_000, 1, "DEFERRED"));
        dev.pointsman.gateway.tenancy.UsageEvent event = dev.pointsman.gateway.tenancy.SettlementTestEvents.settling(request, new java.math.BigDecimal("0.000035"), 75, block);
        jdbc.update("insert into usage_events (org_id, api_key_id, model, provider, prompt_tokens, completion_tokens, total_tokens, cost_usd, cache_hit,"
                + " status, origin, usage_provenance, event_id, request_id, created_at) values (?, ?, 'm', 'p', 0, 0, 75, 0.000035, false, 200,"
                + " 'UPSTREAM', 'OBSERVED', ?, ?, now())", UUID.randomUUID(), UUID.randomUUID(), request, request);
        assertThat(first.deliver(event, ledger)).isEqualTo(dev.pointsman.gateway.tenancy.SettlementDelivery.Result.SETTLED);
        assertThat(applyState(ids.get(0))).isEqualTo("OWED");
        assertThat(counterValue(counter)).as("the counter holds the estimate until the applier runs").isEqualTo(1_000_000);
        ReconcileApplier.PassReport report = applier(executor, 3).pass();
        assertThat(report.applied()).isEqualTo(1);
        assertThat(applyState(ids.get(0))).isEqualTo("APPLIED");
        assertThat(counterValue(counter)).isEqualTo(35);
        assertThat(seq()).isEqualTo(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void transactionFirstWithoutTheApplierIsRefusedAtBoot() {
        ObjectProvider<JdbcTemplate> j = mock(ObjectProvider.class);
        when(j.getIfAvailable()).thenReturn(jdbc);
        ObjectProvider<org.springframework.transaction.PlatformTransactionManager> t = mock(ObjectProvider.class);
        when(t.getIfAvailable()).thenReturn(new DataSourceTransactionManager(new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())));
        ReservationManifest first = new ReservationManifest(true, j, t, new SimpleMeterRegistry(), "/var/lib/pointsman/journal", 35, true, LIFETIME);
        ObjectProvider<RedisScriptExecutor> r = mock(ObjectProvider.class);
        when(r.getIfAvailable()).thenReturn(executor);
        ObjectProvider<BudgetTrustStore> tr = mock(ObjectProvider.class);
        when(tr.getIfAvailable()).thenReturn(trust);
        assertThatThrownBy(() -> new ReconcileApplier(first, j, r, tr, new SimpleMeterRegistry(), false, LIFETIME, 3, 1000, 100))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("apply-enabled");
    }

    // ── Slice S5, the retirement rules (design 6) in the manual-recovery scope ────────────────────────────────────

    @Test
    void anOperationOfAnOlderGenerationIsPreservedWhenNoInclusionCoversItAndVoidWhenASettledInclusionDoes() {
        // The tag was attested to generation 2 (no inclusions): an operation of generation 1 is preserved, fenced.
        UUID recovery = UUID.randomUUID();
        jdbc.update("update budget_trust set generation = 2, recovery_id = ? where tag = ?", recovery, tag);
        liveEpoch(2);
        UUID uncovered = owed(counter, -999_965, serverNowMs(), 1);
        assertThat(applier(executor, 3).pass().preserved()).isEqualTo(1);
        assertThat(applyState(uncovered)).isEqualTo("PRESERVED");
        assertThat(applyStatus(uncovered)).isEqualTo("preserved_no_inclusion");
        assertThat(counterValue(counter)).isEqualTo(1_000_000);
        assertThat(jdbc.queryForObject("select state from budget_trust where tag = ?", String.class, tag))
                .as("preserving old work fences the CURRENT generation durably").isEqualTo("FENCED");
        verify(trust).invalidate(tag);
        // A recovery that derived its balances from the charges included this reservation as SETTLED: void, untouched.
        UUID covered = owed(counter, -999_965, serverNowMs(), 1);
        jdbc.update("insert into recovery_inclusions (recovery_id, counter_reservation_id, counter_key, bucket_id, basis, included_micros)"
                + " values (?, ?, ?, '2026-09', 'SETTLED', 35)", recovery, covered, counter);
        assertThat(applier(executor, 3).pass().applied()).isEqualTo(1);
        assertThat(applyState(covered)).isEqualTo("VOID");
        assertThat(applyStatus(covered)).isEqualTo("void_included_settled");
        assertThat(counterValue(counter)).as("nothing applied: the recovered balance already holds the actual").isEqualTo(1_000_000);
        assertThat(seq()).isZero();
        // Included at its bound: the bound-to-recovery adjustment is outside this scope - preserved, said so.
        UUID bound = owed(counter, -999_965, serverNowMs(), 1);
        jdbc.update("insert into recovery_inclusions (recovery_id, counter_reservation_id, counter_key, bucket_id, basis, included_micros)"
                + " values (?, ?, ?, '2026-09', 'UNRESOLVED_BOUND', 1000000)", recovery, bound, counter);
        assertThat(applier(executor, 3).pass().preserved()).isEqualTo(1);
        assertThat(applyStatus(bound)).isEqualTo("preserved_unresolved_bound_inclusion");
    }

    /** v1 qualification Q02.12 (24 September 2026): TWO recovery generations later, operations of generations 1 and 2 are
     *  both preserved (never applied to the attested balance), one the recovery's inclusions hold is void, and repeated
     *  passes leave all of it exactly where it is. */
    @Test
    void lateSettlementsAfterTwoRecoveryGenerationsArePreservedOrVoidAndRepeatsChangeNothing() {
        UUID recovery3 = UUID.randomUUID();
        jdbc.update("update budget_trust set generation = 3, recovery_id = ? where tag = ?", recovery3, tag);
        liveEpoch(3);
        UUID fromGen1 = owed(counter, -999_965, serverNowMs(), 1);
        UUID fromGen2 = owed(counter, -500_000, serverNowMs(), 2);
        UUID covered = owed(counter, -999_965, serverNowMs(), 1);
        jdbc.update("insert into recovery_inclusions (recovery_id, counter_reservation_id, counter_key, bucket_id, basis, included_micros)"
                + " values (?, ?, ?, '2026-09', 'SETTLED', 35)", recovery3, covered, counter);
        for (int pass = 1; pass <= 3; pass++) {
            applier(executor, 3).pass();
            assertThat(applyState(fromGen1)).as("pass " + pass).isEqualTo("PRESERVED");
            assertThat(applyState(fromGen2)).as("pass " + pass).isEqualTo("PRESERVED");
            assertThat(applyState(covered)).as("pass " + pass).isEqualTo("VOID");
            assertThat(counterValue(counter)).as("pass " + pass + ": the attested balance is never touched").isEqualTo(1_000_000);
            assertThat(seq()).as("pass " + pass).isZero();
        }
    }

    @Test
    void anOperationOfAFutureGenerationIsRefusedAndPreserved() {
        UUID future = owed(counter, -999_965, serverNowMs(), 5);
        assertThat(applier(executor, 3).pass().preserved()).isEqualTo(1);
        assertThat(applyStatus(future)).isEqualTo("refuse_future_generation");
        assertThat(counterValue(counter)).isEqualTo(1_000_000);
        verify(trust).invalidate(tag);
    }

    @Test
    void aFailureAfterPreservingCannotLeaveTheDurableTagTrusted() {
        UUID id = owed(counter, -1_000_001, serverNowMs(), 1);
        org.mockito.Mockito.doThrow(new IllegalStateException("invalidation unavailable"))
                .when(trust).invalidate(any());
        assertThatThrownBy(() -> applier(executor, 3).pass()).isInstanceOf(IllegalStateException.class);
        assertThat(applyState(id)).isEqualTo("PRESERVED");
        assertThat(jdbc.queryForObject("select state from budget_trust where tag = ?", String.class, tag))
                .as("the fence commits with PRESERVED, before optional notification").isEqualTo("FENCED");
    }

    @Test
    void aRejectedPreservationRollsBackItsFenceInTheSameStatement() {
        UUID id = owed(counter, -1_000_001, serverNowMs(), 1);
        jdbc.execute("alter table counter_reservation add constraint reject_test_preservation check "
                + "(counter_reservation_id <> '" + id + "'::uuid or apply_state <> 'PRESERVED') not valid");
        try {
            assertThatThrownBy(() -> applier(executor, 3).pass())
                    .isInstanceOf(org.springframework.dao.DataAccessException.class);
            assertThat(applyState(id)).isEqualTo("APPLYING");
            assertThat(jdbc.queryForObject("select state from budget_trust where tag = ?", String.class, tag))
                    .isEqualTo("TRUSTED");
        } finally {
            jdbc.execute("alter table counter_reservation drop constraint reject_test_preservation");
            jdbc.update("delete from counter_reservation where counter_reservation_id = ?", id);
        }
    }

    @Test
    void preservingAnOrphanOperationCreatesAFenceInsteadOfAllowingFreshTrust() {
        UUID id = owed();
        jdbc.update("delete from budget_trust where tag = ?", tag);
        assertThat(applier(executor, 3).pass().preserved()).isEqualTo(1);
        assertThat(applyState(id)).isEqualTo("PRESERVED");
        assertThat(jdbc.queryForObject("select state from budget_trust where tag = ?", String.class, tag))
                .isEqualTo("FENCED");
    }

    /** The applier must keep up with the settlement rate (400 operations per second at the qualified 200 rps): two
     *  thousand owed operations on the test containers drain well inside ten seconds - the pin that catches the
     *  per-operation and per-batch costs the two in-line attempts of 19 September fell to (a row update per operation,
     *  then a full-table census per batch). */
    @Test
    void twoThousandOwedOperationsDrainWithinTheRateBudget() {
        List<String> keys = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) {
            String key = "{" + tag + "}:limitrule:" + UUID.randomUUID() + ":2026-09";
            raw.opsForValue().set(key, "100000000");
            raw.opsForSet().add(counters, key);
            keys.add(key);
        }
        long created = serverNowMs();
        List<Object[]> rows = new java.util.ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            rows.add(new Object[] {UUID.randomUUID(), UUID.randomUUID(), keys.get(i % 20), UUID.randomUUID(), -999_965L, created, LIFETIME, BUCKET});
        }
        jdbc.batchUpdate("insert into counter_reservation (counter_reservation_id, request_id, instance_id, generation, counter_key, rule_id,"
                + " bucket_id, period_start, period_end, reserved_micros, upper_bound_micros, state, settled_micros, apply_state,"
                + " apply_delta_micros, op_created_ms, op_lifetime_ms, op_bucket_ms) values (?, ?, 'test', 1, ?, ?, '2026-09', now() - interval '1 day',"
                + " now() + interval '1 day', 1000000, 1000000, 'SETTLED', 35, 'OWED', ?, ?, ?, ?)", rows);
        ReconcileApplier applier = applier(executor, 3);
        long t0 = System.nanoTime();
        int applied = 0;
        while (applied < 2000 && System.nanoTime() - t0 < 30_000_000_000L) applied += applier.pass().applied();
        long seconds = (System.nanoTime() - t0) / 1_000_000_000L;
        assertThat(applied).isEqualTo(2000);
        assertThat(seconds).as("2,000 operations in under 10 s (" + seconds + " s)").isLessThan(10);
        for (String key : keys) assertThat(counterValue(key)).isEqualTo(100_000_000L - 100 * 999_965L);
    }

    // ── v1 qualification, gate 2 pause drill (25 September 2026) ─────────────────────────────────────────────────
    // Three 1.5 s counter-store pauses PRESERVED 62 operations and fenced the tag for the rest of the run: while the
    // breaker was open every claimed operation failed at once with RedisBreakerOpenException, went back to OWED, and the
    // scheduled drain loop re-claimed the same full batch again and again, so max-attempts (64) was spent in seconds on
    // calls that never reached the store. Two of them had applied with the reply lost; preserved, they read as owed.

    /** An executor whose counter-store breaker is open for the whole test. */
    private RedisScriptExecutor breakerOpen() {
        dev.pointsman.gateway.redis.RedisBreaker breaker = new dev.pointsman.gateway.redis.RedisBreaker(1, 600_000);
        try {
            breaker.call("trip", () -> { throw new org.springframework.dao.QueryTimeoutException("paused"); });
        } catch (RuntimeException expected) {
            // the one health failure that opens it
        }
        assertThat(breaker.state()).isEqualTo("open");
        return new RedisScriptExecutor(factory, breaker);
    }

    private int attempts(UUID id) {
        return jdbc.queryForObject("select apply_attempts from counter_reservation where counter_reservation_id = ?", Integer.class, id);
    }

    @Test
    void aCallTheOpenBreakerNeverMadeIsNotAnAttemptAndNeverPreserves() {
        UUID id = owed();
        ReconcileApplier applier = applier(breakerOpen(), 1);
        for (int i = 0; i < 5; i++) {
            ReconcileApplier.PassReport report = applier.pass();
            assertThat(report.preserved()).as("pass " + i).isZero();
        }
        assertThat(applyState(id)).isEqualTo("OWED");
        assertThat(attempts(id)).as("no call reached the store").isZero();
        verify(trust, never()).fence(any(), anyLong(), any());
        verify(trust, never()).invalidate(any());
        assertThat(applier(executor, 1).pass().applied()).as("the store answers again: applied once").isEqualTo(1);
        assertThat(counterValue(counter)).isEqualTo(35);
    }

    @Test
    void theScheduledDrainDoesNotReclaimAFailingBatchWithinOneRun() {
        List<UUID> ids = new java.util.ArrayList<>();
        long created = serverNowMs();
        for (int i = 0; i < 150; i++) ids.add(owed(counter, -1, created, 1));
        ReconcileApplier applier = applier(breakerOpen(), 3);
        for (int run = 0; run < 3; run++) applier.scheduled();
        for (UUID id : ids) {
            assertThat(applyState(id)).isEqualTo("OWED");
            assertThat(attempts(id)).isZero();
        }
        verify(trust, never()).invalidate(any());
        ReconcileApplier healthy = applier(executor, 3);
        int applied = 0;
        for (int i = 0; i < 5 && applied < 150; i++) applied += healthy.pass().applied();
        assertThat(applied).isEqualTo(150);
        assertThat(counterValue(counter)).isEqualTo(1_000_000 - 150);
    }

    @Test
    void aStoreFailureStopsThePassAndOnlyTheOperationThatReachedItCounts() {
        RedisScriptExecutor timingOut = mock(RedisScriptExecutor.class);
        when(timingOut.stringScript(any())).thenReturn(mock(org.springframework.data.redis.core.script.RedisScript.class));
        when(timingOut.evalString(any(), any(), any(String[].class)))
                .thenThrow(new org.springframework.dao.QueryTimeoutException("Redis command timed out"));
        long created = serverNowMs();
        List<UUID> ids = List.of(owed(counter, -1, created, 1), owed(counter, -1, created, 1), owed(counter, -1, created, 1));
        ReconcileApplier.PassReport report = applier(timingOut, 3).pass();
        assertThat(report.claimed()).isEqualTo(3);
        assertThat(report.preserved()).isZero();
        int attempted = 0;
        for (UUID id : ids) {
            assertThat(applyState(id)).isEqualTo("OWED");
            attempted += attempts(id);
        }
        assertThat(attempted).as("the store failed once; the rest of the batch waits for the next run").isEqualTo(1);
        verify(timingOut, org.mockito.Mockito.times(1)).evalString(any(), any(), any(String[].class));
    }

    @Test
    void anApplyWhoseReplyWasLostSurvivesABreakerWindowAndReplaysAsADuplicate() {
        long created = serverNowMs();
        UUID id = owed(counter, -2430, created, 1);
        // The apply ran; its reply was lost (the pause). The row is OWED again with one real attempt spent.
        assertThat(applier(executor, 2).pass().applied()).isEqualTo(1);
        jdbc.update("update counter_reservation set apply_state = 'OWED', apply_status = 'call_failed:QueryTimeoutException'"
                + " where counter_reservation_id = ?", id);
        ReconcileApplier open = applier(breakerOpen(), 2);
        for (int i = 0; i < 10; i++) open.pass();
        assertThat(applyState(id)).as("never preserved for calls that were not made").isEqualTo("OWED");
        assertThat(applier(executor, 2).pass().applied()).isEqualTo(1);
        assertThat(applyStatus(id)).isEqualTo("duplicate");
        assertThat(counterValue(counter)).as("touched once").isEqualTo(1_000_000 - 2430);
        verify(trust, never()).fence(any(), anyLong(), any());
        verify(trust, never()).invalidate(any());
    }
}
