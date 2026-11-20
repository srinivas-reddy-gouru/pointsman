package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.core.limit.CalendarAnchor;
import dev.pointsman.gateway.core.limit.CalendarBucket;
import dev.pointsman.gateway.core.limit.LimitAction;
import dev.pointsman.gateway.core.limit.LimitAmount;
import dev.pointsman.gateway.core.limit.LimitAttribute;
import dev.pointsman.gateway.core.limit.LimitRule;
import dev.pointsman.gateway.core.limit.LimitWindow;
import dev.pointsman.gateway.core.scope.ScopePath;
import dev.pointsman.gateway.core.shadow.ScopePathShadow;
import dev.pointsman.gateway.core.store.Derivation;
import dev.pointsman.gateway.core.store.LimitRuleSnapshot;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.IdentityBundle.Limits;
import dev.pointsman.gateway.identity.TestBundles;
import dev.pointsman.gateway.ratelimit.recovery.ReconcileApplier;
import dev.pointsman.gateway.redis.RedisScriptExecutor;
import dev.pointsman.gateway.tenancy.SettlementReservation;
import dev.pointsman.gateway.tenancy.SettlementTestEvents;
import dev.pointsman.gateway.tenancy.UsageEvent;
import dev.pointsman.gateway.tenancy.UsageEventRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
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

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Q07.04 (v1 qualification, gate 7): the ORDINARY budget-period rollover, end to end on the release profile's settlement
 * path, against a real Redis 7 (the counters, the epoch, the markers) and a real PostgreSQL 16 (the migrated schema: the
 * trust row, the reservation manifest, the charges, the ledger). Proposed as
 * {@code aMonthlyCapResetsExactlyAtTheBoundaryAndALateSettlementStaysInItsMonth} by
 * {@code v1-qualification-20260924/analysis/g7-boundary-and-recovery-map.md}; it closes the gap that map records: no
 * engine-level test put last-second spend of a month beside first-second spend of the next on real counters, and none
 * drove an UNFENCED rollover through admission and settlement.
 *
 * <p>What is real: ONE engine whose application clock steps across the boundary (one process crossing midnight); the
 * ordinary monthly BLOCK cost rule on one identity; the production trust store over the budget_trust row (generation 1,
 * installed on first use - no attestation, no fence); the manifest with transaction-first settlement exactly as the v1
 * release profile runs it ({@code POINTSMAN_BUDGET_MANIFEST_ENABLED}, {@code ..._RECONCILE_TRANSACTION_FIRST},
 * {@code ..._RECONCILE_APPLY_ENABLED}); the delivery transaction ({@link ReservationManifest#deliver}) fed the engine's
 * OWN settlement block; the {@link ReconcileApplier} running the owed adjustment through {@code reconcile_delta.lua}.
 * Not exercised here: the journal file wrapper around the delivery (UsageJournalTest, ExactlyOnceAccountingTest).
 *
 * <p>The boundary is the NEXT UTC month boundary after the counter store's own clock, and the application clock sits
 * 100 ms either side of it. It is upcoming in real time deliberately: the applier decides whether an adjustment may still
 * land from the period's end plus the grace against the STORE's clock, so a fixed past month would be (correctly)
 * PRESERVED instead of applied and the late-settlement routing would go untested. The Redis server clock is never moved;
 * every expiry asserted is read back from Redis.
 */
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("Q07.04: an ordinary monthly cap rolls over exactly at the boundary; a late settlement stays in its own month")
class MonthRolloverSettlementTest extends AbstractRedisStrategyTest {

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");
    static boolean migrated;

    private final UUID orgId = UUID.randomUUID();
    private final UUID orgScope = Derivation.orgScopeId(orgId);
    private final ScopePath orgPath = ScopePathShadow.derive(null, orgId).path();
    private final UUID keyId = UUID.randomUUID();
    private final LimitWindow monthly = new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.MONTH,
            new CalendarAnchor(ZoneId.of("UTC"), LocalTime.MIDNIGHT, 1));

    private JdbcTemplate jdbc;
    private DataSourceTransactionManager txm;
    private SimpleMeterRegistry meters;
    private ReservationManifest manifest;
    private JdbcBudgetTrustStore trust;
    private LimitRuleSnapshot snapshot;
    private RateLimitProperties props;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        jdbc = new JdbcTemplate(ds);
        txm = new DataSourceTransactionManager(ds);
        if (!migrated) {
            org.flywaydb.core.Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
            migrated = true;
        }
        meters = new SimpleMeterRegistry();
        manifest = new ReservationManifest(true, provider(jdbc), provider(txm), meters,
                "/var/lib/pointsman/journal", 35, true, 3_600_000L);
        ObjectProvider<BudgetStoreChecks> noStoreChecks = provider(null);
        trust = new JdbcBudgetTrustStore(jdbc, meters, java.time.Clock.systemUTC(), noStoreChecks);
        props = new RateLimitProperties();
        props.setRpmWindowMillis(86_400_000);
        props.setTpmWindowMillis(86_400_000);
        snapshot = mock(LimitRuleSnapshot.class);
        // the ORDINARY monthly cap: one BLOCK cost rule of 1.00 at the org, the same rule and identity on both sides
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(new LimitRule(
                Derivation.limitRuleId("org", "budget", orgId), orgScope, Map.of(), List.of(), LimitAmount.COST,
                new BigDecimal("1"), monthly, LimitAction.BLOCK, LimitAttribute.SCOPE, null)));
    }

    @AfterEach
    void unbind() {
        org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(value);
        return p;
    }

    /** One process's engine: its clock is the application clock the test steps. */
    private LimitRuleEngine engine(Clock clock) {
        RateLimitStrategyRegistry reg = new RateLimitStrategyRegistry(
                List.of(new TokenBucketStrategy(executor, clock)), "token-bucket");
        LimitRuleEngine engine = new LimitRuleEngine(snapshot, props, provider(reg), provider(executor), meters, clock,
                new PlatformCeilingRules(props),
                new DefaultKeyCeilingRules(new dev.pointsman.gateway.tenancy.AuthProperties(null, null), new RateLimitProperties()),
                trust);
        engine.setReservationManifest(manifest);
        return engine;
    }

    private ReconcileApplier applier() {
        return new ReconcileApplier(manifest, provider(jdbc), provider(executor), provider(trust),
                new SimpleMeterRegistry(), true, 3_600_000L, 64, 30_000L, 100);
    }

    /** Each request carries its own identity, bound as the servlet filter binds it (the manifest's request id). */
    private static UUID newRequest() {
        UUID requestId = UUID.randomUUID();
        org.springframework.mock.web.MockHttpServletRequest request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setAttribute(dev.pointsman.gateway.observability.RequestCorrelationFilter.GATEWAY_REQUEST_ID, requestId);
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));
        return requestId;
    }

    private IdentityBundle bundle() {
        return TestBundles.bundle(keyId, true, orgId, null, null,
                Limits.NONE, Limits.NONE, Limits.NONE, Limits.NONE, List.of());
    }

    private String counterKey(CalendarBucket bucket) {
        return CounterSlot.tagged(orgScope.toString(),
                LimitRuleEngine.KEY_PREFIX + Derivation.limitRuleId("org", "budget", orgId) + ":" + bucket.id());
    }

    private long counter(String key) {
        String v = raw.opsForValue().get(key);
        return v == null ? -1 : Long.parseLong(v);
    }

    private long serverNowMs() {
        Long ms = raw.execute((org.springframework.data.redis.core.RedisCallback<Long>) c -> c.serverCommands().time());
        return ms == null ? System.currentTimeMillis() : ms;
    }

    /** The counter's absolute expiry by the store's own clock: its server time plus its remaining PTTL. */
    private long expiresAtMs(String key) {
        Long pttl = raw.getExpire(key, TimeUnit.MILLISECONDS);
        assertThat(pttl).as("%s carries an expiry", key).isNotNull().isPositive();
        return serverNowMs() + pttl;
    }

    private Map<String, Object> row(UUID requestId) {
        List<Map<String, Object>> rows = jdbc.queryForList("select counter_reservation_id, counter_key, bucket_id, period_start,"
                + " period_end, reserved_micros, state, settled_micros, apply_state, apply_delta_micros from counter_reservation"
                + " where request_id = ?", requestId);
        assertThat(rows).as("one cost counter, one reservation row, for request %s", requestId).hasSize(1);
        return rows.get(0);
    }

    private static long millis(Object ts) {
        return ((Timestamp) ts).getTime();
    }

    /** The ledger as the delivery sees it: a repository double over THIS schema's usage_events, inside the delivery's
     *  own transaction connection (ReservationManifestTest's double). */
    private UsageEventRepository ledger() {
        UsageEventRepository ledger = mock(UsageEventRepository.class);
        when(ledger.existsByEventId(any())).thenAnswer(inv ->
                jdbc.queryForObject("select count(*) from usage_events where event_id = ?", Long.class, (UUID) inv.getArgument(0)) > 0);
        when(ledger.saveAndFlush(any())).thenAnswer(inv -> {
            UsageEvent e = inv.getArgument(0);
            jdbc.update("insert into usage_events (org_id, api_key_id, model, provider, prompt_tokens, completion_tokens, total_tokens,"
                    + " cost_usd, cache_hit, status, origin, usage_provenance, event_id, request_id, created_at)"
                    + " values (?, ?, 'model', 'provider', 0, 0, ?, ?, false, 200, 'UPSTREAM', 'OBSERVED', ?, ?, now())",
                    orgId, keyId, e.getTotalTokens(), e.getCostUsd(), e.getEventId(), e.getRequestId());
            return e;
        });
        return ledger;
    }

    @Test
    @DisplayName("the old cap refuses before midnight, the new month has its own allowance and cap, and the old month's late settlement lands only on the old month")
    void aMonthlyCapResetsExactlyAtTheBoundaryAndALateSettlementStaysInItsMonth() {
        long serverNow = serverNowMs();
        Instant boundary = ZonedDateTime.ofInstant(Instant.ofEpochMilli(serverNow), ZoneOffset.UTC)
                .toLocalDate().withDayOfMonth(1).plusMonths(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        Instant before = boundary.minusMillis(100);
        Instant after = boundary.plusMillis(100);
        AtomicReference<Instant> now = new AtomicReference<>(before);
        Clock applicationClock = new Clock() {
            @Override public ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(ZoneId zone) { return this; }
            @Override public Instant instant() { return now.get(); }
        };
        LimitRuleEngine engine = engine(applicationClock);
        CalendarBucket oldMonth = CalendarBucket.of(monthly, before);
        CalendarBucket newMonth = CalendarBucket.of(monthly, after);
        assertThat(oldMonth.end()).as("the fixture's instants straddle exactly one month boundary").isEqualTo(boundary);
        assertThat(newMonth.start()).isEqualTo(boundary);
        assertThat(newMonth.id()).isNotEqualTo(oldMonth.id());
        String oldKey = counterKey(oldMonth);
        String newKey = counterKey(newMonth);

        // ---- 100 ms before midnight: spend near the cap, and the cap refuses what would exceed it ----
        UUID reqA = newRequest();
        LimitRuleEngine.Count a = engine.attempt(bundle(), orgPath, 0, new BigDecimal("0.9"));
        assertThat(a.costVerdict()).as("ordinary admission: generation 1, no fence, no attestation").isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(a.fenceReason()).isNull();
        assertThat(counter(oldKey)).as("the old month's counter holds the reservation").isEqualTo(900_000);
        Map<String, Object> rowA = row(reqA);
        assertThat(rowA.get("state")).isEqualTo("ADMITTED");
        assertThat(rowA.get("counter_key")).isEqualTo(oldKey);
        assertThat(rowA.get("bucket_id")).isEqualTo(oldMonth.id());
        assertThat(millis(rowA.get("period_end"))).isEqualTo(boundary.toEpochMilli());
        // the engine installs the bucket's expiry as a DURATION from its own clock: period remaining + the grace
        long oldTtl = raw.getExpire(oldKey, TimeUnit.MILLISECONDS);
        assertThat(Math.abs(oldTtl - (100 + LimitRuleEngine.BUCKET_GRACE_MILLIS)))
                .as("old bucket: 100 ms of its period left plus the %d ms grace", LimitRuleEngine.BUCKET_GRACE_MILLIS)
                .isLessThan(5_000);

        UUID reqB = newRequest();
        LimitRuleEngine.Count b = engine.attempt(bundle(), orgPath, 0, new BigDecimal("0.2"));
        assertThat(b.wouldRefuse()).as("0.9 + 0.2 > 1.00 in the old month").isEqualTo("budget:org");
        assertThat(b.costVerdict()).isEqualTo(RuleCostVerdict.REFUSE);
        assertThat(counter(oldKey)).as("all or nothing: the refusal reserved nothing").isEqualTo(900_000);
        assertThat(row(reqB).get("state")).isEqualTo("REFUSED");

        // ---- the application clock crosses the boundary: 100 ms after midnight ----
        now.set(after);
        UUID reqC = newRequest();
        LimitRuleEngine.Count c = engine.attempt(bundle(), orgPath, 0, new BigDecimal("0.9"));
        assertThat(c.costVerdict()).as("a new month is a new allowance: 0.9 fits in 1.00 again").isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(c.fenceReason()).as("an ordinary rollover never fences").isNull();
        assertThat(c.budgetRemaining()).as("what is left is the NEW month's: 1.00 - 0.90").contains(new BigDecimal("0.100000"));
        assertThat(counter(newKey)).as("the new month's counter holds only the new reservation").isEqualTo(900_000);
        assertThat(counter(oldKey)).as("the old month's counter is untouched by the rollover").isEqualTo(900_000);
        Map<String, Object> rowC = row(reqC);
        assertThat(rowC.get("counter_key")).isEqualTo(newKey);
        assertThat(rowC.get("bucket_id")).isEqualTo(newMonth.id());
        assertThat(millis(rowC.get("period_start"))).isEqualTo(boundary.toEpochMilli());
        long newTtl = raw.getExpire(newKey, TimeUnit.MILLISECONDS);
        assertThat(Math.abs(newTtl - (newMonth.end().toEpochMilli() - after.toEpochMilli() + LimitRuleEngine.BUCKET_GRACE_MILLIS)))
                .as("new bucket: its whole period plus the grace").isLessThan(5_000);
        assertThat(raw.getExpire(oldKey, TimeUnit.MILLISECONDS))
                .as("the old bucket outlives its period: still inside its grace after the rollover")
                .isGreaterThan(LimitRuleEngine.BUCKET_GRACE_MILLIS - 60_000);

        UUID reqD = newRequest();
        LimitRuleEngine.Count d = engine.attempt(bundle(), orgPath, 0, new BigDecimal("0.2"));
        assertThat(d.wouldRefuse()).as("the new month enforces its own cap: 0.9 + 0.2 > 1.00").isEqualTo("budget:org");
        assertThat(counter(newKey)).isEqualTo(900_000);
        assertThat(row(reqD).get("state")).isEqualTo("REFUSED");

        // ---- the OLD month's request settles late, after the boundary, through the release profile's path ----
        a.reconcile(0, new BigDecimal("0.5"));
        SettlementReservation block = a.settlementReservation();
        assertThat(block.counters).hasSize(1);
        assertThat(block.counters.get(0).legacyAdjustment).as("transaction-first: no Redis adjustment before the record")
                .isEqualTo("DEFERRED");
        assertThat(counter(oldKey)).as("the estimate stays reserved until the applier runs").isEqualTo(900_000);
        UsageEvent settledA = SettlementTestEvents.settling(reqA, new BigDecimal("0.5"), 75, block);
        UsageEventRepository ledger = ledger();
        assertThat(manifest.deliver(settledA, ledger)).isEqualTo(ReservationManifest.Result.SETTLED);
        assertThat(counter(oldKey)).as("still the estimate: the owed adjustment has not run").isEqualTo(900_000);

        ReconcileApplier.PassReport pass = applier().pass();
        assertThat(pass.applied()).as("the late adjustment is applied, not preserved: its period's grace has not elapsed")
                .isEqualTo(1);
        assertThat(pass.preserved()).isZero();
        // THE MONETARY ASSERTIONS FIRST: where the money landed, before how the rows describe it
        assertThat(counter(oldKey)).as("THE OLD MONTH carries the actual: 0.9 reserved - 0.4 refunded = 0.5").isEqualTo(500_000);
        assertThat(counter(newKey)).as("THE NEW MONTH is untouched by the old month's settlement").isEqualTo(900_000);
        Map<String, Object> settled = row(reqA);
        assertThat(settled.get("state")).isEqualTo("SETTLED");
        assertThat(settled.get("apply_state")).isEqualTo("APPLIED");
        assertThat(((Number) settled.get("apply_delta_micros")).longValue()).as("0.5 actual - 0.9 reserved").isEqualTo(-400_000);
        assertThat(settled.get("counter_key")).as("the owed operation named the OLD month's counter").isEqualTo(oldKey);
        assertThat(row(reqC).get("state")).as("the new month's reservation is not settled by the old month's record")
                .isEqualTo("ADMITTED");
        assertThat(Math.abs(expiresAtMs(oldKey) - (boundary.toEpochMilli() + LimitRuleEngine.BUCKET_GRACE_MILLIS)))
                .as("after the apply, the old counter expires at its period end plus the grace, by the store's clock")
                .isLessThan(5_000);

        // ---- repeats change nothing ----
        assertThat(manifest.deliver(settledA, ledger)).as("the same record again").isEqualTo(ReservationManifest.Result.ALREADY_SETTLED);
        assertThat(applier().pass().claimed()).as("nothing is owed twice").isZero();
        // a lost acknowledgement: the apply landed but the row still says OWED - the store's marker answers duplicate
        jdbc.update("update counter_reservation set apply_state = 'OWED', apply_status = null where request_id = ?", reqA);
        ReconcileApplier.PassReport replay = applier().pass();
        assertThat(replay.applied()).as("recorded as applied again").isEqualTo(1);
        assertThat(counter(oldKey)).as("but the counter moved once").isEqualTo(500_000);
        assertThat(counter(newKey)).isEqualTo(900_000);
        assertThat(jdbc.queryForObject("select count(*) from usage_charges where event_id = ?", Long.class, reqA))
                .as("one charge for the one counter").isEqualTo(1);
        assertThat(jdbc.queryForObject("select micros from usage_charges where event_id = ?", Long.class, reqA)).isEqualTo(500_000);

        // ---- the new month's own request settles in the new month only ----
        c.reconcile(0, new BigDecimal("0.3"));
        assertThat(manifest.deliver(SettlementTestEvents.settling(reqC, new BigDecimal("0.3"), 75, c.settlementReservation()), ledger))
                .isEqualTo(ReservationManifest.Result.SETTLED);
        assertThat(applier().pass().applied()).isEqualTo(1);
        assertThat(counter(newKey)).as("the new month: 0.9 reserved - 0.6 refunded").isEqualTo(300_000);
        assertThat(counter(oldKey)).as("the old month unchanged by the new month's settlement").isEqualTo(500_000);
        assertThat(meters.find("pointsman.budget.fenced").counters())
                .as("no fence anywhere in an ordinary rollover").allMatch(m -> m.count() == 0);
    }
}
