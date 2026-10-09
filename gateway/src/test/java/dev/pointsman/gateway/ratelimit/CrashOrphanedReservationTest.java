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
import dev.pointsman.gateway.ratelimit.recovery.ReservationResolver;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import dev.pointsman.gateway.tenancy.SettlementTestEvents;
import dev.pointsman.gateway.tenancy.UsageEvent;
import dev.pointsman.gateway.tenancy.UsageEventRepository;
import dev.pointsman.gateway.tenancy.UsageJournal;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * CRASH-ORPHANED RESERVATIONS (design 6a row D; live drill of 9 October 2026: a gateway SIGKILLed with 40 requests in
 * flight left 40 ADMITTED reservations held forever, the unresolved gauge at 0 and the alert silent). End to end over
 * real PostgreSQL (Flyway + the manifest's DDL) and real Redis 7: the real engine admits, the manifest records, the
 * delivery transaction and the applier settle (transaction-first, the v1 profile), the resolver detects, the evidence
 * report lists, and the operator's procedure - fence, evidence, attestation - resolves.
 *
 * <p>The crash itself is what boot recovery leaves in the database: the request's ONE ledger row written from its
 * journal intent (503 {@code accounting_interrupted}, usage UNKNOWN, zero cost, event id = request id - exactly what
 * {@code UsageJournal.beginRequest} writes) and, for a request that had begun a send, its UNKNOWN provider dispatch.
 * Every expected balance is this test's own arithmetic, never read back from the code under test.
 */
@DisplayName("crash-orphaned reservations: held, counted, listed, alerted, and resolved only by fence -> evidence -> attestation")
class CrashOrphanedReservationTest extends AbstractRedisStrategyTest {

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");
    static boolean migrated;

    static final long RESERVE = 100_000L;   // 0.10 USD per request, in micros
    static final long CAP = 1_000_000L;     // the 1.00 USD monthly org cap

    private final UUID orgId = UUID.randomUUID();
    private final UUID orgScope = Derivation.orgScopeId(orgId);
    private final String tag = orgScope.toString();
    private final ScopePath orgPath = ScopePathShadow.derive(null, orgId).path();
    private final UUID keyId = UUID.randomUUID();
    private final LimitWindow monthly = new LimitWindow(LimitWindow.Kind.CALENDAR, 1, LimitWindow.Unit.MONTH,
            new CalendarAnchor(ZoneId.of("UTC"), LocalTime.MIDNIGHT, 1));

    private JdbcTemplate jdbc;
    private DataSourceTransactionManager txm;
    private ReservationManifest manifest;
    private JdbcBudgetTrustStore trust;
    private LimitRuleSnapshot snapshot;
    private RateLimitProperties props;
    private LimitRuleEngine engine;
    private final SimpleMeterRegistry resolverMeters = new SimpleMeterRegistry();

    @BeforeEach
    void setUp() {
        DriverManagerDataSource ds = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        jdbc = new JdbcTemplate(ds);
        txm = new DataSourceTransactionManager(ds);
        if (!migrated) {
            org.flywaydb.core.Flyway.configure().dataSource(ds).locations("classpath:db/migration").load().migrate();
            migrated = true;
        }
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        manifest = new ReservationManifest(true, provider(jdbc), provider(txm), meters,
                "/var/lib/pointsman/journal", 35, true, 3_600_000L);
        trust = new JdbcBudgetTrustStore(jdbc, meters, Clock.systemUTC(), provider(null));
        props = new RateLimitProperties();
        props.setRpmWindowMillis(86_400_000);
        props.setTpmWindowMillis(86_400_000);
        snapshot = mock(LimitRuleSnapshot.class);
        when(snapshot.rulesAt(orgScope)).thenReturn(List.of(new LimitRule(
                Derivation.limitRuleId("org", "budget", orgId), orgScope, Map.of(), List.of(), LimitAmount.COST,
                new BigDecimal("1"), monthly, LimitAction.BLOCK, LimitAttribute.SCOPE, null)));
        RateLimitStrategyRegistry reg = new RateLimitStrategyRegistry(
                List.of(new TokenBucketStrategy(executor, Clock.systemUTC())), "token-bucket");
        engine = new LimitRuleEngine(snapshot, props, provider(reg), provider(executor), meters, Clock.systemUTC(),
                new PlatformCeilingRules(props),
                new DefaultKeyCeilingRules(new dev.pointsman.gateway.tenancy.AuthProperties(null, null), new RateLimitProperties()),
                trust);
        engine.setReservationManifest(manifest);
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

    private ReservationResolver resolver() {
        return new ReservationResolver(manifest, provider(jdbc), provider(executor), provider((BudgetTrustStore) trust),
                resolverMeters, true, 1000, 3_600_000L, 50);
    }

    private double unresolvedGauge() {
        return resolverMeters.get("pointsman.budget.reservation.unresolved").gauge().value();
    }

    private ReconcileApplier applier() {
        return new ReconcileApplier(manifest, provider(jdbc), provider(executor), provider((BudgetTrustStore) trust),
                new SimpleMeterRegistry(), true, 3_600_000L, 64, 30_000L, 100);
    }

    private BudgetEvidenceService evidence() {
        UsageJournal journal = mock(UsageJournal.class);
        when(journal.enabled()).thenReturn(true);
        when(journal.heldRecords()).thenReturn(List.of());
        when(journal.archivedHeld()).thenReturn(new UsageJournal.ArchivedScan(List.of(), List.of()));
        return new BudgetEvidenceService(jdbc, provider(manifest), provider(journal), provider(executor),
                provider((AdminAuditor) null), new SimpleMeterRegistry());
    }

    private BudgetAttestationService attestation() {
        BudgetEvidenceService report = evidence();
        return new BudgetAttestationService(jdbc, new TransactionTemplate(txm), mock(AdminAuditor.class), provider(executor),
                provider((BudgetTrustStore) trust), new SimpleMeterRegistry(), provider(report));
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
        return TestBundles.bundle(keyId, true, orgId, null, null, Limits.NONE, Limits.NONE, Limits.NONE, Limits.NONE, List.of());
    }

    private LimitRuleEngine.Count spend(UUID requestId, String usd) {
        return engine.attempt(bundle(), orgPath, 0, new BigDecimal(usd));
    }

    private String costKey() {
        return CounterSlot.tagged(tag, LimitRuleEngine.KEY_PREFIX + Derivation.limitRuleId("org", "budget", orgId)
                + ":" + CalendarBucket.of(monthly, Instant.now()).id());
    }

    private long counter() {
        String v = raw.opsForValue().get(costKey());
        return v == null ? -1 : Long.parseLong(v);
    }

    private Map<String, Object> reservation(UUID requestId) {
        return jdbc.queryForMap("select state, apply_state, apply_status, generation, reserved_micros from counter_reservation"
                + " where request_id = ?", requestId);
    }

    private long generation() {
        return jdbc.queryForObject("select generation from budget_trust where tag = ?", Long.class, tag);
    }

    /** What boot recovery writes from a request intent the dead process never settled (UsageJournal.beginRequest). */
    private void interruptedRow(UUID requestId) {
        jdbc.update("insert into usage_events (org_id, api_key_id, model, provider, prompt_tokens, completion_tokens, total_tokens,"
                + " cost_usd, cache_hit, status, error_type, origin, usage_provenance, event_id, request_id, created_at)"
                + " values (?, ?, 'gpt-load', 'openai', 0, 0, 0, 0, false, 503, 'accounting_interrupted', 'UPSTREAM', 'UNKNOWN',"
                + " ?, ?, now())", orgId, keyId, requestId, requestId);
    }

    /** What boot recovery writes from a dispatch intent whose send's outcome was never observed. */
    private void unknownDispatch(UUID requestId) {
        jdbc.update("insert into provider_dispatches (dispatch_id, request_id, sequence_no, rung_no, try_no, org_id, api_key_id,"
                + " provider, model, streaming, dispatched_at, outcome, usage_provenance)"
                + " values (?, ?, 1, 1, 1, ?, ?, 'openai', 'gpt-load', false, now(), 'UNKNOWN', 'UNKNOWN')",
                UUID.randomUUID(), requestId, orgId, keyId);
    }

    /** An ordinary failure row (status and type an exit writes; observed provenance). */
    private void ordinaryFailureRow(UUID requestId) {
        jdbc.update("insert into usage_events (org_id, api_key_id, model, provider, prompt_tokens, completion_tokens, total_tokens,"
                + " cost_usd, cache_hit, status, error_type, origin, usage_provenance, event_id, request_id, created_at)"
                + " values (?, ?, 'gpt-load', 'openai', 0, 0, 0, 0, false, 502, 'provider_error', 'UPSTREAM', 'OBSERVED',"
                + " ?, ?, now())", orgId, keyId, requestId, requestId);
    }

    /** The ledger as the delivery sees it (MonthRolloverSettlementTest's double over this schema's usage_events). */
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
    @DisplayName("a SIGKILL with requests in flight: their holds stay, are counted and listed; the floor carries them; attestation resolves without a regrant")
    void crashOrphanedReservationsAreHeldVisibleAndResolvedByTheProcedure() {
        UsageEventRepository ledger = ledger();

        // ---- before the crash: one request settles normally (0.10 reserved, 0.05 billed) ----
        UUID settled = newRequest();
        LimitRuleEngine.Count s = spend(settled, "0.1");
        assertThat(s.costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        s.reconcile(0, new BigDecimal("0.05"));
        assertThat(manifest.deliver(SettlementTestEvents.settling(settled, new BigDecimal("0.05"), 10, s.settlementReservation()),
                ledger)).isEqualTo(ReservationManifest.Result.SETTLED);
        assertThat(applier().pass().applied()).isEqualTo(1);
        assertThat(counter()).as("the settled request carries its actual").isEqualTo(50_000);

        // ---- in flight at the SIGKILL: two requests admitted and never settled ----
        UUID dispatched = newRequest();
        assertThat(spend(dispatched, "0.1").costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        UUID undispatched = newRequest();
        assertThat(spend(undispatched, "0.1").costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        // ---- and two that are NOT crash orphans: a slow request still running on a live replica, and an ADMITTED row
        //      beside an ordinary terminal row (a release whose RELEASED write failed): neither is this criterion's ----
        UUID slow = newRequest();
        LimitRuleEngine.Count slowCount = spend(slow, "0.1");
        assertThat(slowCount.costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        UUID ordinary = newRequest();
        assertThat(spend(ordinary, "0.1").costVerdict()).isEqualTo(RuleCostVerdict.ADMIT);
        ordinaryFailureRow(ordinary);
        long held = 50_000 + 4 * RESERVE;
        assertThat(counter()).isEqualTo(held);

        // ---- boot recovery on the dead process's journal: one 503 UNKNOWN row per in-flight request, and the send that
        //      had begun recovers as an UNKNOWN dispatch ----
        interruptedRow(dispatched);
        unknownDispatch(dispatched);
        interruptedRow(undispatched);
        jdbc.update("update counter_reservation set created_at = created_at - interval '60 seconds' where request_id = any(?)",
                (Object) new UUID[] {dispatched, undispatched, slow, ordinary});

        // ---- DETECTION: marked in place, the state and the counter untouched, counted by the alert's gauge ----
        ReservationResolver resolver = resolver();
        resolver.pass();
        assertThat(reservation(dispatched).get("state")).isEqualTo("ADMITTED");
        assertThat(reservation(dispatched).get("apply_status")).isEqualTo("reserve_unresolved:interrupted_dispatched");
        assertThat(reservation(undispatched).get("state")).isEqualTo("ADMITTED");
        assertThat(reservation(undispatched).get("apply_status")).isEqualTo("reserve_unresolved:interrupted_no_dispatch_record");
        assertThat(reservation(slow).get("apply_status")).as("a live request is never touched").isNull();
        assertThat(reservation(ordinary).get("apply_status")).as("an ordinary terminal row is not the crash signature").isNull();
        assertThat(counter()).as("NOTHING is refunded because a process died").isEqualTo(held);
        assertThat(raw.opsForHash().get(LimitRuleEngine.reserveMarkerKey(tag, dispatched), "state"))
                .as("the reserve marker still says held").isEqualTo("held");
        assertThat(unresolvedGauge()).as("pointsman_budget_reservation_unresolved: the 15-minute alert's input").isEqualTo(2.0);
        for (int repeat = 0; repeat < 3; repeat++) resolver.pass();
        assertThat(unresolvedGauge()).as("repeat passes count each once").isEqualTo(2.0);
        assertThat(counter()).isEqualTo(held);

        // ---- IDENTIFICATION: the evidence report lists each one; the floor carries every ADMITTED hold ----
        BudgetEvidenceService.Report before = evidence().report(tag);
        assertThat(before.generation()).isEqualTo(1);
        BudgetEvidenceService.Unresolved listed = before.unresolvedReservations();
        assertThat(listed.total()).isEqualTo(2);
        assertThat(listed.limit()).isEqualTo(BudgetEvidenceService.UNRESOLVED_LIST_LIMIT);
        assertThat(listed.items()).extracting(BudgetEvidenceService.UnresolvedReservation::requestId)
                .containsExactlyInAnyOrder(dispatched.toString(), undispatched.toString());
        BudgetEvidenceService.UnresolvedReservation d = listed.items().stream()
                .filter(i -> i.requestId().equals(dispatched.toString())).findFirst().orElseThrow();
        assertThat(d.counterKey()).isEqualTo(costKey());
        assertThat(d.generation()).isEqualTo(1);
        assertThat(d.state()).isEqualTo("ADMITTED");
        assertThat(d.reservedMicros()).isEqualTo(RESERVE);
        assertThat(d.reason()).isEqualTo("interrupted_dispatched");
        assertThat(d.dispatches()).isEqualTo(1);
        assertThat(d.dispatchOutcomes()).containsExactly("UNKNOWN");
        assertThat(d.createdAt()).isNotNull();
        BudgetEvidenceService.UnresolvedReservation u = listed.items().stream()
                .filter(i -> i.requestId().equals(undispatched.toString())).findFirst().orElseThrow();
        assertThat(u.reason()).isEqualTo("interrupted_no_dispatch_record");
        assertThat(u.dispatches()).isZero();
        assertThat(u.dispatchOutcomes()).isEmpty();
        BudgetEvidenceService.Counter c = before.counters().stream().filter(x -> x.counterKey().equals(costKey()))
                .findFirst().orElseThrow();
        assertThat(c.settled()).isEqualTo(50_000);
        assertThat(c.outstanding()).as("the four ADMITTED holds, orphans included").isEqualTo(4 * RESERVE);
        long floor = 50_000 + 4 * RESERVE;
        assertThat(c.attestationFloor()).isEqualTo(floor);

        // ---- RESOLUTION: fence, then attest ----
        BudgetAttestationService ops = attestation();
        assertThat(ops.fence(tag, 1L, "drill-2026-10-09", "crash-orphaned reservations").changed()).isTrue();
        newRequest();
        assertThat(spend(null, "0.01").costVerdict()).as("a fenced tag admits nothing").isNotEqualTo(RuleCostVerdict.ADMIT);

        assertThatThrownBy(() -> ops.attest(tag, 1L, "under the floor", Map.of(costKey(), floor - 1)))
                .isInstanceOf(BudgetAttestationService.BelowEvidenceFloor.class).hasMessageContaining(Long.toString(floor));
        assertThat(generation()).as("a refused attestation changes nothing").isEqualTo(1);
        resolver.pass();
        assertThat(unresolvedGauge()).as("still unresolved").isEqualTo(2.0);

        BudgetAttestationService.Attested attested = ops.attest(tag, 1L,
                "drill-2026-10-09: no provider usage for the 2 interrupted requests; held at their reserves", Map.of(costKey(), floor));
        assertThat(attested.generation()).isEqualTo(2);
        resolver.pass();
        assertThat(unresolvedGauge()).as("superseded by the attestation: the alert resolves").isZero();
        assertThat(evidence().report(tag).unresolvedReservations().total()).isZero();
        assertThat(reservation(dispatched).get("state")).as("the rows themselves are kept as they were").isEqualTo("ADMITTED");

        // a repeat of the old attestation: 409, nothing written
        assertThatThrownBy(() -> ops.attest(tag, 1L, "replayed", Map.of(costKey(), floor)))
                .isInstanceOf(IllegalStateException.class).isNotInstanceOf(BudgetAttestationService.BelowEvidenceFloor.class)
                .hasMessageContaining("generation changed");
        assertThat(generation()).isEqualTo(2);
        assertThat(jdbc.queryForObject("select count(*) from budget_counter_init where tag = ? and generation = 3",
                Integer.class, tag)).isZero();

        // NO REGRANT: the new generation starts at the attested floor, so only CAP - floor remains
        newRequest();
        assertThat(spend(null, "0.56").costVerdict()).as("0.45 + 0.56 > 1.00").isEqualTo(RuleCostVerdict.REFUSE);
        UUID after = newRequest();
        assertThat(spend(after, "0.55").costVerdict()).as("0.45 + 0.55 <= 1.00").isEqualTo(RuleCostVerdict.ADMIT);
        assertThat(counter()).isEqualTo(CAP);

        // LATE SETTLEMENT, existing rules: an orphan cannot settle beside its interrupted row (a conflict, nothing written) ...
        assertThatThrownBy(() -> manifest.deliver(SettlementTestEvents.settling(dispatched, new BigDecimal("0.1"), 10,
                SettlementTestEvents.reservation(tag, 1, SettlementTestEvents.counter(
                        jdbc.queryForObject("select counter_reservation_id from counter_reservation where request_id = ?",
                                UUID.class, dispatched), costKey(), CalendarBucket.of(monthly, Instant.now()).id(), RESERVE, 1,
                        "DEFERRED"))), ledger))
                .isInstanceOf(ReservationManifest.SettlementConflictException.class);
        assertThat(reservation(dispatched).get("state")).isEqualTo("ADMITTED");
        // ... and the slow live request of the old generation settles, its owed adjustment PRESERVED (never applied
        // under the attested generation, never voided: an attestation includes no reservation)
        slowCount.reconcile(0, new BigDecimal("0.08"));
        assertThat(manifest.deliver(SettlementTestEvents.settling(slow, new BigDecimal("0.08"), 10, slowCount.settlementReservation()),
                ledger)).isEqualTo(ReservationManifest.Result.SETTLED);
        assertThat(applier().pass().preserved()).isEqualTo(1);
        assertThat(reservation(slow).get("apply_state")).isEqualTo("PRESERVED");
        assertThat(counter()).as("no double subtraction, no regrant").isEqualTo(CAP);
        resolver.pass();
        assertThat(unresolvedGauge()).isZero();
    }
}
