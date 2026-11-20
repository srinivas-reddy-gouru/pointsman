package dev.pointsman.gateway.retention;

import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.IdentityAdminService.LimitSpec;
import dev.pointsman.gateway.ratelimit.RateLimitProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import dev.pointsman.gateway.quality.QualityEvidenceService;
import dev.pointsman.gateway.quality.QualityProperties;
import dev.pointsman.gateway.quality.audit.QualityAuditJob;
import dev.pointsman.gateway.quality.audit.QualityAuditJobRepository;
import dev.pointsman.gateway.quality.audit.QualityAuditService;
import dev.pointsman.gateway.quality.judge.QualityJudgeService;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import dev.pointsman.gateway.ratelimit.ReservationManifest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.random.RandomGenerator;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Retention-a — the nightly purge, on a real Postgres with the real V1–V23 (native SQL against
 * migration-defined tables, the {@code BudgetRollupServiceTest} harness). The service is constructed
 * MANUALLY per test (the {@code DecisionLogWriterTest} pattern) so each pin picks its own knobs;
 * {@code purge(now)} takes time as a parameter, so nothing here sleeps or reads a clock.
 *
 * <p>Pins (each held RED by its named mutation before landing):
 * <ul>
 *   <li><b>M-KEEP-SIDE</b> — rows NEWER than every cutoff survive a purge, per table. Asserting only
 *       the delete side would pass against {@code delete all}. Mutation: flip a cutoff comparison → red.</li>
 *   <li><b>M-TENANT-ISOLATION</b> — org A's shorter retention never deletes org B's rows of the same
 *       age. Mutation: drop the tenant/org_id predicate → red.</li>
 *   <li><b>M-CAP-INTERACTION</b> — the ruled asymmetry, on ONE over-cap tenant: decision_log purges at
 *       the OPERATOR CAP (min), budget_rollup at the tenant's full value. The subtle wrong
 *       implementation — applying the tenant value uniformly — passes every other pin and fails this
 *       one. Mutation: ignore the cap → red.</li>
 *   <li><b>M-LIVE-PERIOD</b> — the CURRENT tumbling window's budget_rollup rows survive even when the
 *       retention cutoff passes the window boundary (reachable: long window + short retention).
 *       Mutation: drop the current-window guard → red.</li>
 *   <li><b>M-BILLING-SPLIT</b> — usage_events ignores the tenant knob entirely (operator knob only):
 *       a tenant at the 30-day floor cannot shorten the billing ledger. Mutation: purge usage_events
 *       with the tenant value → red.</li>
 *   <li><b>M-IDEMPOTENT</b> — a second run at the same {@code now} deletes zero rows.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = "pointsman.test.context-fork=retention")
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class RetentionServiceTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16");

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.jpa.database-platform", () -> "org.hibernate.dialect.PostgreSQLDialect");
        registry.add("spring.jpa.properties.hibernate.type.preferred_instant_jdbc_type",
                () -> "TIMESTAMP_WITH_TIMEZONE");
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");   // entities validate against V1–V23
        registry.add("spring.flyway.enabled", () -> "true");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired IdentityAdminService identityAdmin;
    @Autowired QualityAuditJobRepository auditJobs;
    @Autowired PlatformTransactionManager txManager;

    private static final long DAY = Duration.ofDays(1).toMillis();

    /** A fixed, deterministic "now" — purge() takes it as a parameter, so no wall-clock anywhere. */
    private final Instant now = Instant.parse("2026-07-19T12:00:00Z");

    @BeforeEach
    void wipe() {
        jdbc.update("delete from guardrail_events");
        jdbc.update("delete from budget_rollup");
        jdbc.update("delete from decision_log");
        jdbc.update("delete from usage_events");
        jdbc.update("delete from provider_dispatches");
        jdbc.update("delete from api_keys");
        jdbc.update("delete from users");
        jdbc.update("delete from apps");
        jdbc.update("delete from organizations");
        jdbc.update("delete from quality_audit_jobs");
        jdbc.update("delete from quality_aux_attempts");
    }

    // ── builders ─────────────────────────────────────────────────────────────

    private RetentionService service(int tenantDefault, int usageDays, int cap, int batch,
                                     boolean reportOnly, long windowMillis) {
        return service(tenantDefault, usageDays, cap, batch, reportOnly, windowMillis, 365, 90, 90);
    }

    private RetentionService service(int tenantDefault, int usageDays, int cap, int batch,
                                     boolean reportOnly, long windowMillis,
                                     int guardrailCompliance, int guardrailFlag, int guardrailDegraded) {
        RateLimitProperties props = new RateLimitProperties();
        props.setBudgetWindowMillis(windowMillis);
        return new RetentionService(jdbc, new SimpleMeterRegistry(), props,
                tenantDefault, usageDays, cap, batch, reportOnly,
                guardrailCompliance, guardrailFlag, guardrailDegraded, 3650, 30);
    }

    private RetentionService service() {
        return service(365, 730, 30, 10_000, false, DAY);
    }

    private void cacheHitSample(Instant at) {
        jdbc.update("insert into cache_hit_samples (occurred_at, hit_type, tenant_id, similarity) "
                + "values (?, 'semantic', 'org-x', 0.95)", Timestamp.from(at));
    }

    private void guardrailEvent(String action, Instant at) {
        jdbc.update("insert into guardrail_events (occurred_at, tenant_id, guardrail_name, stage, "
                + "action, mode) values (?, 'org-x', 'pii', 'input', ?, 'enforce')",
                Timestamp.from(at), action);
    }

    private UUID org(String name, Integer retentionDays) {
        UUID id = identityAdmin.createOrganization(name, LimitSpec.NONE).getId();
        if (retentionDays != null) {
            // through the REAL write path (floor and all), not a backdoor column poke
            identityAdmin.updateOrganizationRetention(id, retentionDays);
        }
        return id;
    }

    private Instant daysAgo(int days) {
        return now.minus(Duration.ofDays(days));
    }

    private void usageEvent(UUID orgId, Instant at) {
        jdbc.update("insert into usage_events (org_id, created_at, prompt_tokens, completion_tokens, "
                + "total_tokens, cache_hit) values (?, ?, 0, 0, 0, false)", orgId, Timestamp.from(at));
    }

    private void providerDispatch(UUID orgId, Instant at) {
        jdbc.update("insert into provider_dispatches (dispatch_id, request_id, sequence_no, rung_no, try_no, "
                + "org_id, provider, model, streaming, dispatched_at, outcome, usage_provenance) "
                + "values (?, ?, 1, 1, 1, ?, 'openai', 'gpt-4o-mini', false, ?, 'UNKNOWN', 'UNKNOWN')",
                UUID.randomUUID(), UUID.randomUUID(), orgId, Timestamp.from(at));
    }

    private void decision(String tenant, Instant at) {
        jdbc.update("insert into decision_log (decision_id, ts, tenant, strategy, action, candidates) "
                + "values (?, ?, ?, 'bandit', 'openai:gpt-4o-mini', '[]')",
                UUID.randomUUID().toString(), Timestamp.from(at), tenant);
    }

    private void rollupRow(UUID orgId, Instant windowStart) {
        jdbc.update("insert into budget_rollup (entity_type, entity_id, window_start, org_id, "
                + "spend_micros, request_count, as_of) values ('ORG', ?, ?, ?, 1000, 1, ?)",
                orgId, Timestamp.from(windowStart), orgId, Timestamp.from(now));
    }

    private long count(String table, String where, Object... args) {
        Long n = jdbc.queryForObject("select count(*) from " + table + " where " + where, Long.class, args);
        return n == null ? 0 : n;
    }

    // ── the pins ─────────────────────────────────────────────────────────────

    @Test
    @DisplayName("M-KEEP-SIDE: each table keeps its younger-than-cutoff rows and loses the older — both sides asserted")
    void keepSideAndDeleteSideOfEveryTable() {
        UUID o = org("Acme", null);   // default 365; decision_log capped at 30; usage_events at 730
        usageEvent(o, daysAgo(800));                        // > 730 → delete
        usageEvent(o, daysAgo(700));                        // < 730 → KEEP
        decision(o.toString(), daysAgo(40));                // > min(365,30)=30 → delete
        decision(o.toString(), daysAgo(20));                // < 30 → KEEP
        rollupRow(o, daysAgo(400));                         // > 365 → delete
        rollupRow(o, daysAgo(300));                         // < 365 → KEEP

        RetentionService.RunReport r = service().purge(now);

        assertThat(r.usageEvents()).isEqualTo(1);
        assertThat(r.decisionLog()).isEqualTo(1);
        assertThat(r.budgetRollup()).isEqualTo(1);
        assertThat(count("usage_events", "created_at = ?", Timestamp.from(daysAgo(700))))
                .as("the 700-day usage row is INSIDE the 730-day billing window").isEqualTo(1);
        assertThat(count("decision_log", "ts = ?", Timestamp.from(daysAgo(20))))
                .as("the 20-day decision is inside the 30-day cap").isEqualTo(1);
        assertThat(count("budget_rollup", "window_start = ?", Timestamp.from(daysAgo(300))))
                .as("the 300-day rollup window is inside the 365-day default").isEqualTo(1);
        assertThat(count("usage_events", "created_at = ?", Timestamp.from(daysAgo(800)))).isZero();
        assertThat(count("decision_log", "ts = ?", Timestamp.from(daysAgo(40)))).isZero();
        assertThat(count("budget_rollup", "window_start = ?", Timestamp.from(daysAgo(400)))).isZero();
    }

    @Test
    @DisplayName("provider_dispatches follows usage_events' operator-only billing window, never a tenant's retention")
    void providerDispatchesFollowTheBillingWindow() {
        UUID shortTenant = org("ShortDispatches", 30);   // a tenant at the floor must not shorten billing evidence
        providerDispatch(shortTenant, daysAgo(800));     // > 730 → delete
        providerDispatch(shortTenant, daysAgo(100));     // inside 730, though far past the tenant's 30 → KEEP

        RetentionService.RunReport r = service().purge(now);

        assertThat(r.providerDispatches()).isEqualTo(1);
        assertThat(count("provider_dispatches", "dispatched_at = ?", Timestamp.from(daysAgo(100))))
                .as("a 100-day dispatch row is inside the 730-day billing window whatever the tenant set")
                .isEqualTo(1);
        assertThat(count("provider_dispatches", "dispatched_at = ?", Timestamp.from(daysAgo(800)))).isZero();
    }

    @Test
    @DisplayName("M-TENANT-ISOLATION: org A at the floor never shortens org B's retention — same-age rows, opposite fates")
    void perTenantIsolation() {
        UUID a = org("Short", 30);
        UUID b = org("Default", null);   // 365
        decision(a.toString(), daysAgo(40));
        decision(b.toString(), daysAgo(40));
        rollupRow(a, daysAgo(40));
        rollupRow(b, daysAgo(40));

        // cap disabled (≤0) so this pin isolates the TENANT dimension, not the cap
        service(365, 730, 0, 10_000, false, DAY).purge(now);

        assertThat(count("decision_log", "tenant = ?", a.toString())).as("A's 40d decision purged at 30").isZero();
        assertThat(count("decision_log", "tenant = ?", b.toString())).as("B's SAME-AGE decision kept at 365").isEqualTo(1);
        assertThat(count("budget_rollup", "org_id = ?", a)).as("A's 40d rollup window purged").isZero();
        assertThat(count("budget_rollup", "org_id = ?", b)).as("B's same-age rollup window kept").isEqualTo(1);
    }

    @Test
    @DisplayName("M-CAP-INTERACTION: one over-cap tenant — decision_log purges at the cap, budget_rollup at the full tenant value")
    void capGovernsDecisionLogButNotBudgetRollup() {
        UUID o = org("LongKeeper", 400);   // > the 30-day cap
        decision(o.toString(), daysAgo(40));    // inside 400, OUTSIDE the cap → delete
        decision(o.toString(), daysAgo(20));    // inside the cap → KEEP
        rollupRow(o, daysAgo(500));             // outside 400 → delete
        rollupRow(o, daysAgo(200));             // inside 400 (cap does NOT apply here) → KEEP

        service().purge(now);   // cap 30

        assertThat(count("decision_log", "ts = ?", Timestamp.from(daysAgo(40))))
                .as("min(400, cap 30) = 30 governs decision_log — the tenant value must NOT win").isZero();
        assertThat(count("decision_log", "ts = ?", Timestamp.from(daysAgo(20)))).isEqualTo(1);
        assertThat(count("budget_rollup", "window_start = ?", Timestamp.from(daysAgo(500)))).isZero();
        assertThat(count("budget_rollup", "window_start = ?", Timestamp.from(daysAgo(200))))
                .as("budget_rollup honors the tenant's 400 uncapped — the cap must NOT bleed over").isEqualTo(1);
    }

    @Test
    @DisplayName("M-LIVE-PERIOD: the current tumbling window survives even when the retention cutoff passes its boundary")
    void currentWindowIsNeverPurged() {
        // A LONG window (100 days) makes the guard genuinely reachable: the current window began 40
        // days ago, and a 30-day retention puts the cutoff INSIDE the current window.
        long window = Duration.ofDays(100).toMillis();
        Instant currentStart = Instant.ofEpochMilli((now.toEpochMilli() / window) * window);
        assertThat(Duration.between(currentStart, now))
                .as("precondition: cutoff (30d) must fall AFTER the current window's start, or this pin is vacuous")
                .isGreaterThan(Duration.ofDays(30));

        UUID o = org("Edge", 30);
        rollupRow(o, currentStart);                                    // the LIVE window — older than the cutoff
        rollupRow(o, currentStart.minusMillis(window));                // the previous window → delete-eligible

        service(365, 730, 30, 10_000, false, window).purge(now);

        assertThat(count("budget_rollup", "window_start = ?", Timestamp.from(currentStart)))
                .as("the window the sweep is actively rebuilding must survive ANY retention setting").isEqualTo(1);
        assertThat(count("budget_rollup", "window_start = ?", Timestamp.from(currentStart.minusMillis(window))))
                .as("the previous window is past the cutoff and goes").isZero();
    }

    @Test
    @DisplayName("M-BILLING-SPLIT: a tenant at the 30-day floor cannot touch the billing ledger — usage_events follows the operator knob only")
    void tenantRetentionNeverGovernsUsageEvents() {
        UUID o = org("Floor", 30);
        usageEvent(o, daysAgo(100));    // WAY past the tenant's 30 — inside the operator's 730
        usageEvent(o, daysAgo(800));    // past the operator knob → delete
        decision(o.toString(), daysAgo(100));   // the tenant value DOES govern here (via the cap) → delete

        RetentionService.RunReport r = service().purge(now);

        assertThat(count("usage_events", "created_at = ?", Timestamp.from(daysAgo(100))))
                .as("the billing row survives the tenant's floor retention — operator knob governs").isEqualTo(1);
        assertThat(count("usage_events", "created_at = ?", Timestamp.from(daysAgo(800)))).isZero();
        assertThat(count("decision_log", "tenant = ?", o.toString())).isZero();
        assertThat(r.usageEvents()).isEqualTo(1);
    }

    @Test
    @DisplayName("M-IDEMPOTENT: a second run at the same instant deletes nothing (absolute cutoffs, not last-run-relative)")
    void secondRunIsANoOp() {
        UUID o = org("Twice", null);
        usageEvent(o, daysAgo(800));
        decision(o.toString(), daysAgo(40));
        rollupRow(o, daysAgo(400));

        RetentionService svc = service();
        assertThat(svc.purge(now).total()).isEqualTo(3);
        RetentionService.RunReport second = svc.purge(now);
        assertThat(second.total()).as("same cutoffs, nothing left to match").isZero();
    }

    @Test
    @DisplayName("report-only runs the same predicates as counts and deletes NOTHING")
    void reportOnlyDeletesNothing() {
        UUID o = org("Audit", null);
        usageEvent(o, daysAgo(800));
        decision(o.toString(), daysAgo(40));
        rollupRow(o, daysAgo(400));

        RetentionService.RunReport r = service(365, 730, 30, 10_000, true, DAY).purge(now);

        assertThat(r.reportOnly()).isTrue();
        assertThat(r.total()).as("the report counts what WOULD go").isEqualTo(3);
        assertThat(count("usage_events", "1=1")).isEqualTo(1);
        assertThat(count("decision_log", "1=1")).isEqualTo(1);
        assertThat(count("budget_rollup", "1=1")).isEqualTo(1);
    }

    @Test
    @DisplayName("batching loops to completion — id-keyed tables and the composite-PK rollup both drain past the batch size")
    void batchingDrainsBeyondOneBatch() {
        UUID o = org("Bulk", null);
        for (int i = 0; i < 10; i++) {
            usageEvent(o, daysAgo(800 + i));
        }
        for (int i = 0; i < 7; i++) {
            rollupRow(o, daysAgo(400 + i));
        }

        RetentionService.RunReport r = service(365, 730, 30, 3, false, DAY).purge(now);

        assertThat(r.usageEvents()).as("10 rows through batch-size 3 → 4 delete rounds").isEqualTo(10);
        assertThat(r.budgetRollup()).as("7 composite-PK rows through batch-size 3").isEqualTo(7);
        assertThat(count("usage_events", "1=1")).isZero();
        assertThat(count("budget_rollup", "1=1")).isZero();
    }

    @Test
    @DisplayName("rows of a deleted/unknown org fall to the operator default, not to immortality")
    void unknownOrgRowsUseTheDefault() {
        UUID ghost = UUID.randomUUID();   // no organizations row
        decision(ghost.toString(), daysAgo(40));     // > capped default (30) → delete
        decision(null, daysAgo(40));                 // null-tenant static row → delete
        decision(ghost.toString(), daysAgo(20));     // inside → keep
        rollupRow(ghost, daysAgo(400));              // > default 365 → delete

        RetentionService.RunReport r = service().purge(now);

        assertThat(r.decisionLog()).isEqualTo(2);
        assertThat(r.budgetRollup()).isEqualTo(1);
        assertThat(count("decision_log", "1=1")).isEqualTo(1);
    }

    @Test
    @DisplayName("boot refuses a floor violation loudly — fail-fast is reject-not-clamp at config time")
    void bootRefusesFloorViolations() {
        assertThatThrownBy(() -> service(365, 364, 30, 10_000, false, DAY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("usage-events-days").hasMessageContaining("365");
        assertThatThrownBy(() -> service(29, 730, 30, 10_000, false, DAY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("tenant-default-days").hasMessageContaining("30");
    }

    /**
     * Review finding 8.11. batchedDelete loops while deleted == batchSize; with batch-size=0 the
     * delete removes nothing and the loop condition is 0 == 0 forever, wedging the nightly purge
     * thread at 02:00 with no error anywhere. The retention floors already refuse at boot rather
     * than clamp; a non-positive batch size follows that precedent.
     */
    @Test
    @DisplayName("8.11: a batch size of zero or less is refused at boot, never looped forever")
    void bootRefusesANonPositiveBatchSize() {
        assertThatThrownBy(() -> service(365, 730, 30, 0, false, DAY))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("batch-size");
        assertThatThrownBy(() -> service(365, 730, 30, -5, false, DAY))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("batch-size");
    }

    // ── retention-c: guardrail_events, per-action, operator-only ─────────────

    @Test
    @DisplayName("M-GUARDRAIL-BOTH-SIDES: per class ruled 365/90/90 — older purged, inside kept; evidence actions ride compliance; unknown actions are bounded, never immortal")
    void guardrailEventsBothSidesPerClass() {
        // compliance class (365): block/redact + their verdict-explaining evidence rows
        for (String a : java.util.List.of("block", "redact", "moderation_categories", "webhook_reason")) {
            guardrailEvent(a, daysAgo(366));   // delete
            guardrailEvent(a, daysAgo(364));   // keep
        }
        guardrailEvent("flag", daysAgo(91));       // delete (90)
        guardrailEvent("flag", daysAgo(89));       // keep
        guardrailEvent("degraded", daysAgo(91));   // delete (90)
        guardrailEvent("degraded", daysAgo(89));   // keep
        // the catch-all: a future action value is bounded at the compliance window
        guardrailEvent("some_future_action", daysAgo(366));   // delete
        guardrailEvent("some_future_action", daysAgo(364));   // keep

        RetentionService.RunReport r = service().purge(now);

        assertThat(r.guardrailEvents()).isEqualTo(7);
        assertThat(count("guardrail_events", "action = 'block'")).isEqualTo(1);
        assertThat(count("guardrail_events", "action = 'moderation_categories'")).isEqualTo(1);
        assertThat(count("guardrail_events", "action = 'webhook_reason'")).isEqualTo(1);
        assertThat(count("guardrail_events", "action = 'flag'")).isEqualTo(1);
        assertThat(count("guardrail_events", "action = 'degraded'")).isEqualTo(1);
        assertThat(count("guardrail_events", "action = 'some_future_action'"))
                .as("close-the-category: an unknown action is bounded, never immortal").isEqualTo(1);
    }

    @Test
    @DisplayName("M-PER-ACTION-ISOLATION: purging flags touches ONLY flags — every other class at the same age survives")
    void perActionIsolation() {
        // all six actions at 60 days: outside flag's window (30 here), inside everyone else's
        for (String a : java.util.List.of("block", "redact", "moderation_categories",
                "webhook_reason", "flag", "degraded")) {
            guardrailEvent(a, daysAgo(60));
        }
        RetentionService.RunReport r =
                service(365, 730, 30, 10_000, false, DAY, 365, 30, 90).purge(now);

        assertThat(r.guardrailEvents()).isEqualTo(1);
        assertThat(count("guardrail_events", "action = 'flag'")).isEqualTo(0);
        assertThat(count("guardrail_events", "action <> 'flag'"))
                .as("one predicate per class, never one predicate for all").isEqualTo(5);
    }

    @Autowired dev.pointsman.gateway.api.admin.OpsGuardrailHealthService health;

    /**
     * THE LOAD-BEARING PIN (the read-window constraint, with teeth): a degradation row at the edge
     * of the health endpoint's maximum offered window (720h) SURVIVES the purge and the health
     * surface still returns it — retention purging inside an offered window would make the page
     * lie by omission in the reassuring direction. Same for a flag row against the activity
     * aggregate. Mutation: move a predicate's cutoff inside the window → the row vanishes from
     * the surface → red. (Real wall-clock here: the health service reads Instant.now(), so the
     * purge runs at the same clock.)
     */
    @Test
    @DisplayName("M-READ-WINDOW: rows at the 720h edge survive the purge and the health surface still serves them")
    void readWindowSurvivesThePurge() {
        Instant realNow = Instant.now();
        Instant edge = realNow.minus(Duration.ofHours(719));
        guardrailEvent("degraded", edge);
        jdbc.update("update guardrail_events set detail = '{\"failed\":\"open\",\"via\":\"monitor\"}'::jsonb "
                + "where action = 'degraded'");
        guardrailEvent("flag", edge);

        service().purge(realNow);

        assertThat(count("guardrail_events", "action = 'degraded'")).isEqualTo(1);
        var pii = health.health(720).rules().stream()
                .filter(rr -> "pii".equals(rr.name())).findFirst().orElseThrow();
        assertThat(pii.degradations().failedOpen())
                .as("the 30-day window the page offers still holds its evidence").isEqualTo(1);
        assertThat(pii.activity().flag().input())
                .as("the enablement decision's evidence survives the purge").isEqualTo(1);
    }

    @Test
    @DisplayName("cache_hit_samples age out at cache-samples-days - the startup announcer's bounded-retention promise, kept")
    void cacheHitSamplesBothSidesOfTheCutoff() {
        Instant now = Instant.parse("2026-08-07T03:40:00Z");
        cacheHitSample(now.minus(31, java.time.temporal.ChronoUnit.DAYS));   // past the 30-day default: goes
        cacheHitSample(now.minus(29, java.time.temporal.ChronoUnit.DAYS));   // inside the window: stays
        RetentionService.RunReport r = service().purge(now);
        assertThat(r.cacheHitSamples()).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from cache_hit_samples", Long.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("guardrail boot floors: compliance below 365 / flag or degraded below the 30-day read window refuse to boot")
    void guardrailBootFloors() {
        assertThatThrownBy(() -> service(365, 730, 30, 10_000, false, DAY, 364, 90, 90))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("guardrail-compliance-days").hasMessageContaining("one-directional");
        assertThatThrownBy(() -> service(365, 730, 30, 10_000, false, DAY, 365, 29, 90))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("guardrail-flag-days").hasMessageContaining("30");
        assertThatThrownBy(() -> service(365, 730, 30, 10_000, false, DAY, 365, 90, 29))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("guardrail-degraded-days").hasMessageContaining("30");
    }

    @Test
    @DisplayName("guardrail idempotency: a second run at the same now deletes zero guardrail rows")
    void guardrailSecondRunIsANoOp() {
        guardrailEvent("flag", daysAgo(120));
        guardrailEvent("block", daysAgo(400));
        RetentionService svc = service();
        assertThat(svc.purge(now).guardrailEvents()).isEqualTo(2);
        assertThat(svc.purge(now).guardrailEvents()).isEqualTo(0);
    }

    // ---- M-4: one instance runs the shared-resource jobs ---------------------------------

    @Autowired javax.sql.DataSource dataSource;

    /**
     * Multi-instance slice C, finding M-4. All N instances began the nightly purge at the same
     * instant: five batched-delete loops each, contending for row locks on usage_events, and a
     * gateway.retention.purged_rows multiplied by the fleet size. The lock makes one instance run
     * and the others count.
     */
    @Test
    void onlyOneInstanceRunsAJobThatWritesSharedRows() throws Exception {
        // The lock's own name, not "retention-purge": this context holds a live RetentionService
        // whose scheduled method takes the production name, and a scene that raced it would be
        // proving the scheduler rather than the lock.
        String job = "slice-c-scene-" + UUID.randomUUID();
        var metersA = new SimpleMeterRegistry();
        var metersB = new SimpleMeterRegistry();
        var lockA = new dev.pointsman.gateway.config.SharedJobLock(dataSource, metersA);
        var lockB = new dev.pointsman.gateway.config.SharedJobLock(dataSource, metersB);
        var inside = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var ranOnA = new java.util.concurrent.atomic.AtomicBoolean(false);
        var ranOnB = new java.util.concurrent.atomic.AtomicBoolean(false);

        Thread a = new Thread(() -> lockA.runExclusively(job, () -> {
            ranOnA.set(true);
            inside.countDown();
            try {
                release.await(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }), "instance-a");
        a.start();
        assertThat(inside.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();

        assertThat(lockB.runExclusively(job, () -> ranOnB.set(true)))
                .as("instance B while A holds it").isFalse();
        assertThat(ranOnB).isFalse();
        assertThat(metersB.counter("gateway.scheduled_job.skipped",
                        "job", job, "reason", "held-elsewhere").count())
                .as("the skip is counted, because a silent skip cannot be told from a dead scheduler")
                .isEqualTo(1.0);
        assertThat(metersB.counter("gateway.scheduled_job.skipped",
                        "job", job, "reason", "no-connection").count())
                .as("and a database problem is a different series, never confused with a working lock")
                .isEqualTo(0.0);

        release.countDown();
        a.join(5_000);
        assertThat(ranOnA).isTrue();

        // and the lock is not sticky: once A is done, B runs
        assertThat(lockB.runExclusively(job, () -> ranOnB.set(true))).isTrue();
        assertThat(ranOnB).isTrue();
    }

    /**
     * THE PROPERTY THAT CHOSE POSTGRES OVER REDIS. A Redis lock is held by an expiry guessed in
     * advance; this one is held by the SESSION. An instance that dies mid-job does not leave the
     * lock stuck for a guessed duration - the connection drops, Postgres reaps the backend, and the
     * next instance takes it immediately. Simulated by closing the holder's connection without
     * unlocking, which is exactly what a killed instance does.
     */
    @Test
    void aLockDiesWithTheInstanceHoldingIt() throws Exception {
        String job = "slice-c-death-" + UUID.randomUUID();
        long key = dev.pointsman.gateway.config.SharedJobLock.lockKey(job);
        var meters = new SimpleMeterRegistry();
        var lock = new dev.pointsman.gateway.config.SharedJobLock(dataSource, meters);

        java.sql.Connection dying = dataSource.getConnection();
        try (var ps = dying.prepareStatement("select pg_try_advisory_lock(?)")) {
            ps.setLong(1, key);
            try (var rs = ps.executeQuery()) {
                assertThat(rs.next() && rs.getBoolean(1)).as("the doomed instance holds it").isTrue();
            }
        }
        assertThat(lock.runExclusively(job, () -> { }))
                .as("nobody else can run while it lives").isFalse();

        dying.close();   // the instance dies: no unlock, just a dropped session

        long deadline = System.currentTimeMillis() + 5_000;
        boolean acquired = false;
        while (!acquired && System.currentTimeMillis() < deadline) {
            acquired = lock.runExclusively(job, () -> { });
            if (!acquired) {
                Thread.sleep(50);
            }
        }
        assertThat(acquired)
                .as("released by the death itself - no expiry to guess, no window with two holders")
                .isTrue();
    }

    // ── the quality audit lane's retention, through the REAL repository on Postgres (AQ56 R5) ──────────

    private QualityAuditService auditService(int retentionDays) {
        QualityProperties props = new Binder(new MapConfigurationPropertySource(Map.of(
                "pointsman.quality.audit.enabled", "true",
                "pointsman.quality.audit.retention-days", String.valueOf(retentionDays),
                "pointsman.quality.judge.provider", "jp",
                "pointsman.quality.judge.model", "jm")))
                .bindOrCreate("pointsman.quality", QualityProperties.class);
        return new QualityAuditService(props, auditJobs, jdbc, new TransactionTemplate(txManager),
                Mockito.mock(QualityJudgeService.class), Mockito.mock(QualityEvidenceService.class),
                new SimpleMeterRegistry(), () -> now, () -> RandomGenerator.of("L64X128MixRandom"));
    }

    private UUID auditJob(String name, QualityAuditJob.Status status, Instant updatedAt) {
        UUID id = UUID.randomUUID();
        QualityAuditJob job = new QualityAuditJob(id, UUID.randomUUID(), "d-" + name, "profile", 1L, "served-model", 0.5,
                updatedAt.minus(Duration.ofHours(1)));
        if (status != QualityAuditJob.Status.SELECTED) job.transition(status, "seeded", updatedAt);
        else job.transition(QualityAuditJob.Status.SELECTED, null, updatedAt);
        auditJobs.saveAndFlush(job);
        return id;
    }

    private Set<UUID> auditJobIds() {
        return jdbc.queryForList("select id from quality_audit_jobs", UUID.class).stream().collect(Collectors.toSet());
    }

    @Test
    @DisplayName("the audit purge, through the real repository on Postgres, removes only finished jobs strictly older than the window and leaves SELECTED, ADMITTED, boundary, young and dependent accounting rows")
    void auditPurgeRemovesOnlyFinishedJobsStrictlyOlderThanTheWindow() {
        Instant cutoff = now.minus(Duration.ofDays(30));
        Instant old = cutoff.minus(Duration.ofDays(1)), young = cutoff.plus(Duration.ofDays(1));
        Set<UUID> purged = Set.of(
                auditJob("old-completed", QualityAuditJob.Status.COMPLETED, old),
                auditJob("old-ungraded", QualityAuditJob.Status.UNGRADED, old),
                auditJob("old-failed", QualityAuditJob.Status.FAILED, old),
                auditJob("old-expired", QualityAuditJob.Status.EXPIRED, old.minus(Duration.ofDays(400))));
        Set<UUID> kept = Set.of(
                auditJob("boundary-completed", QualityAuditJob.Status.COMPLETED, cutoff),   // exactly AT the cutoff: strictly-older rule keeps it
                auditJob("young-completed", QualityAuditJob.Status.COMPLETED, young),
                auditJob("old-selected", QualityAuditJob.Status.SELECTED, old.minus(Duration.ofDays(400))),
                auditJob("old-admitted", QualityAuditJob.Status.ADMITTED, old.minus(Duration.ofDays(400))));
        // a representative dependent accounting row: the JUDGE spend of a purged job, logically linked by decision id only
        jdbc.update("insert into quality_aux_attempts (id, account_id, kind, correlation, state, reserved_micros, actual_micros, "
                + "created_at, deadline_at, settled_at) values (?, 'acct', 'JUDGE', 'd-old-completed', 'SETTLED', 100, 40, ?, ?, ?)",
                UUID.randomUUID(), Timestamp.from(old), Timestamp.from(old.plusSeconds(60)), Timestamp.from(old.plusSeconds(5)));

        assertThat(auditService(30).purge()).isEqualTo(4);
        assertThat(auditJobIds()).containsExactlyInAnyOrderElementsOf(kept).doesNotContainAnyElementsOf(purged);
        assertThat(jdbc.queryForObject("select count(*) from quality_aux_attempts where correlation = 'd-old-completed'", Integer.class))
                .as("the spend ledger is never touched by the audit purge").isEqualTo(1);
        assertThat(auditService(30).purge()).as("a repeat at the same instant deletes nothing").isZero();
        assertThat(auditJobIds()).containsExactlyInAnyOrderElementsOf(kept);
    }

    @Test
    @DisplayName("the audit purge joins its caller's transaction: rolled back, every finished job is still there")
    void auditPurgeIsTransactional() {
        Instant old = now.minus(Duration.ofDays(31));
        Set<UUID> all = Set.of(auditJob("tx-a", QualityAuditJob.Status.COMPLETED, old), auditJob("tx-b", QualityAuditJob.Status.FAILED, old));
        TransactionTemplate outer = new TransactionTemplate(txManager);
        Integer deleted = outer.execute(status -> { int n = auditService(30).purge(); status.setRollbackOnly(); return n; });
        assertThat(deleted).isEqualTo(2);
        assertThat(auditJobIds()).containsExactlyInAnyOrderElementsOf(all);
    }

    // ── R2: billing evidence of a still-unresolved reservation survives the billing-window purge ───────────────

    @SuppressWarnings("unchecked")
    private void ensureManifest() {
        ObjectProvider<JdbcTemplate> j = Mockito.mock(ObjectProvider.class);
        Mockito.when(j.getIfAvailable()).thenReturn(jdbc);
        ObjectProvider<PlatformTransactionManager> t = Mockito.mock(ObjectProvider.class);
        Mockito.when(t.getIfAvailable()).thenReturn(txManager);
        new ReservationManifest(true, j, t, new SimpleMeterRegistry(), "/var/lib/pointsman/journal", 35, false, 3_600_000L);
        jdbc.update("delete from usage_charges");
        jdbc.update("delete from counter_reservation");
    }

    private void reservation(UUID requestId, String state, String applyState, String applyStatus) {
        jdbc.update("insert into counter_reservation (counter_reservation_id, request_id, instance_id, generation, counter_key, rule_id,"
                + " bucket_id, period_start, period_end, reserved_micros, upper_bound_micros, state, apply_state, apply_status, settled_micros)"
                + " values (?, ?, 'gw', 1, '{t1}:limitrule:k:p', ?, 'p', ?, ?, 1000000, 1000000, ?, ?, ?, ?)",
                UUID.randomUUID(), requestId, UUID.randomUUID(), Timestamp.from(daysAgo(901)), Timestamp.from(daysAgo(900)),
                state, applyState, applyStatus, "SETTLED".equals(state) ? 35L : null);
    }

    /** One old (800 d) request: a usage row and one dispatch row, both carrying requestId. */
    private void oldRequest(UUID orgId, UUID requestId) {
        jdbc.update("insert into usage_events (org_id, created_at, prompt_tokens, completion_tokens, total_tokens, cache_hit, request_id) "
                + "values (?, ?, 0, 0, 0, false, ?)", orgId, Timestamp.from(daysAgo(800)), requestId);
        jdbc.update("insert into provider_dispatches (dispatch_id, request_id, sequence_no, rung_no, try_no, "
                + "org_id, provider, model, streaming, dispatched_at, outcome, usage_provenance) "
                + "values (?, ?, 1, 1, 1, ?, 'openai', 'gpt-4o-mini', false, ?, 'UNKNOWN', 'UNKNOWN')",
                UUID.randomUUID(), requestId, orgId, Timestamp.from(daysAgo(800)));
    }

    private boolean evidenceKept(UUID requestId) {
        return count("usage_events", "request_id = ?", requestId) == 1 && count("provider_dispatches", "request_id = ?", requestId) == 1;
    }

    private static final String[][] UNRESOLVED = {
            {"PREPARED", null, null}, {"ADMITTED", null, null}, {"UNKNOWN", null, null},
            {"UNKNOWN", null, "reserve_unresolved:dispatched"}, {"RELEASED", null, "release_pending"},
            {"RELEASED", null, "reserve_unresolved:marker_expired"}, {"SETTLED", "LEGACY_UNKNOWN", null},
            {"SETTLED", "LEGACY_NOT_APPLIED", null}, {"SETTLED", "LEGACY_FENCED", null}, {"SETTLED", "OWED", null},
            {"SETTLED", "APPLYING", null}, {"SETTLED", "PRESERVED", null}, {"SETTLED", null, null}};
    private static final String[][] TERMINAL = {
            {"REFUSED", null, null}, {"RELEASED", null, null}, {"RELEASED", null, "released"},
            {"SETTLED", "LEGACY_APPLIED", null}, {"SETTLED", "LEGACY_NONE", null}, {"SETTLED", "APPLIED", null}, {"SETTLED", "VOID", null}};

    @Test
    @DisplayName("R2: usage and dispatch rows past the billing window are KEPT while their request has an unresolved reservation, and purged once it is terminal")
    void billingEvidenceOfAnUnresolvedReservationIsKeptAndTerminalEvidencePurges() {
        ensureManifest();
        UUID org = org("r2-org", null);
        java.util.List<UUID> kept = new java.util.ArrayList<>(), purged = new java.util.ArrayList<>();
        for (String[] u : UNRESOLVED) { UUID r = UUID.randomUUID(); oldRequest(org, r); reservation(r, u[0], u[1], u[2]); kept.add(r); }
        for (String[] t : TERMINAL) { UUID r = UUID.randomUUID(); oldRequest(org, r); reservation(r, t[0], t[1], t[2]); purged.add(r); }
        UUID mixed = UUID.randomUUID(); oldRequest(org, mixed); reservation(mixed, "SETTLED", "APPLIED", null); reservation(mixed, "SETTLED", "OWED", null);
        kept.add(mixed);
        UUID none = UUID.randomUUID(); oldRequest(org, none); purged.add(none);                       // no reservation at all
        jdbc.update("insert into usage_events (org_id, created_at, prompt_tokens, completion_tokens, total_tokens, cache_hit) "
                + "values (?, ?, 0, 0, 0, false)", org, Timestamp.from(daysAgo(800)));                // pre-V52 row: null request_id

        RetentionService svc = service();
        svc.purge(now);
        for (UUID r : kept) assertThat(evidenceKept(r)).as("kept " + r).isTrue();
        for (UUID r : purged) assertThat(count("usage_events", "request_id = ?", r) + count("provider_dispatches", "request_id = ?", r))
                .as("purged " + r).isZero();
        assertThat(count("usage_events", "request_id is null")).isZero();
        assertThat(svc.retainedUnresolved("usage_events")).isEqualTo(kept.size());
        assertThat(svc.retainedUnresolved("provider_dispatches")).isEqualTo(kept.size());
        assertThat(svc.purge(now).usageEvents()).as("a repeat deletes nothing more").isZero();
    }

    @Test
    @DisplayName("R2: protected rows interleaved with purgeable ones never stall the batched delete; report-only counts exclude them")
    void protectedRowsNeverStallTheBatchesAndReportOnlyExcludesThem() {
        ensureManifest();
        UUID org = org("r2-batch", null);
        int protectedRows = 0;
        for (int i = 0; i < 10; i++) {
            UUID r = UUID.randomUUID(); oldRequest(org, r);
            if (i % 3 == 0) { reservation(r, "UNKNOWN", null, null); protectedRows++; }
        }
        assertThat(service(365, 730, 30, 3, true, DAY).purge(now).usageEvents()).as("report-only").isEqualTo(10 - protectedRows);
        long deleted = assertTimeoutPreemptively(Duration.ofSeconds(20),
                () -> service(365, 730, 30, 3, false, DAY).purge(now).usageEvents());
        assertThat(deleted).isEqualTo(10 - protectedRows);
        assertThat(count("usage_events", "org_id = ?", org)).isEqualTo(protectedRows);
        assertThat(service(365, 730, 30, 3, false, DAY).purge(now).usageEvents()).isZero();
    }

    @Test
    @DisplayName("R2: without the reservation manifest table the billing purge is exactly the age purge it always was")
    void withoutTheManifestTableTheBillingPurgeIsTheAgePurge() {
        jdbc.execute("drop table if exists usage_charges");
        jdbc.execute("drop table if exists counter_reservation");
        UUID org = org("r2-nomanifest", null);
        UUID r = UUID.randomUUID(); oldRequest(org, r);
        RetentionService svc = service();
        RetentionService.RunReport report = svc.purge(now);
        assertThat(report.usageEvents()).isEqualTo(1);
        assertThat(report.providerDispatches()).isEqualTo(1);
        assertThat(svc.retainedUnresolved("usage_events")).isZero();
        ensureManifest();                                                                            // restore for later tests
    }
}
