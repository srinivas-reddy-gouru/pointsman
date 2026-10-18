package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P6a — {@code GET /admin/ops/decisions}, the decision feed's read side. Full-stack on Testcontainers
 * Postgres because {@code decision_log} is a native-SQL, migration-defined table (no JPA entity — the
 * H2 fast path can't create it). Seeds rows directly via JDBC, the shape {@code DecisionLogger} writes:
 * {@code tenant} holds the org UUID string for org-scoped traffic (validated:
 * {@code ApiKeyAuthFilter.namespace} → {@code orgId().toString()}), null for static-strategy rows.
 *
 * <ul>
 *   <li><b>M-CROSS-ORG-ISOLATION</b> — a TENANT_ADMIN / VIEWER sees ONLY their own org's decisions;
 *       the org filter is server-injected from the principal, so a client {@code ?org=} at a foreign
 *       org is ignored; static (null-tenant) rows never leak into a tenant view. Mutation:
 *       {@code resolveOrgScope} honors the client org for a non-ADMIN → the foreign org's rows appear
 *       → red.</li>
 *   <li><b>M-REWARD-PENDING-NOT-ZERO</b> — a decision whose reward has not landed
 *       ({@code reward_at IS NULL}) serializes {@code reward} as ABSENT (null), never 0.0, and carries
 *       no {@code weights}; a settled failure ({@code reward_at} set, {@code reward = 0.0}) serializes
 *       a real 0.0 WITH weights. The wire keeps pending and genuine-zero distinct. Mutation: coalesce
 *       a null reward to 0.0 → the pending row reads 0.0 → red.</li>
 *   <li><b>M-DISCLOSE-WHEN-SAMPLED</b> — the page always carries {@code disclosures.sample_rate} (here
 *       0.25 via config) and {@code disclosures.dropped_total}, so a sampled table can never present
 *       its counts as complete. Mutation: drop the disclosures block → red.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"pointsman.test.context-fork=ops-decisions", "pointsman.decision-log.sample-rate=0.25"})
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class OpsDecisionApiTest {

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
        registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        registry.add("spring.flyway.enabled", () -> "true");
    }

    @LocalServerPort int port;

    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired JdbcTemplate jdbc;

    private final UUID orgA = UUID.randomUUID();
    private final UUID orgB = UUID.randomUUID();

    @BeforeEach
    void seed() {
        jdbc.update("delete from decision_log");
        accounts.deleteAll();

        accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
        accounts.save(new AdminAccount("tenantA", passwordEncoder.encode("pw"), Role.TENANT_ADMIN, orgA));
        accounts.save(new AdminAccount("viewerA", passwordEncoder.encode("pw"), Role.VIEWER, orgA));

        // orgA — a settled posterior pick with a component breakdown.
        insert("dA-settled", orgA, "code", "bandit", "posterior", "claude-sonnet-4-6",
                "[{\"arm\":\"claude-sonnet-4-6\",\"a\":28,\"b\":7},{\"arm\":\"gpt-4o\",\"a\":6,\"b\":11}]",
                0.81, Instant.now(), "{\"latency\":0.90,\"cost\":0.40,\"explicit\":1.00}");
        // orgA — PENDING: reward not landed. reward null, reward_at null, components null.
        insert("dA-pending", orgA, "chat", "bandit", "posterior", "claude-opus-4-8",
                "[{\"arm\":\"claude-opus-4-8\",\"a\":19,\"b\":8}]", null, null, null);
        // orgA — a SETTLED FAILURE: a genuine 0.00 (error_penalty short-circuit), reward_at set.
        insert("dA-zero", orgA, "extract", "bandit", "posterior", "gpt-4o",
                "[{\"arm\":\"gpt-4o\",\"a\":12,\"b\":9}]", 0.0, Instant.now(), "{\"error_penalty\":0.00}");
        // orgB — the cross-tenant row tenantA must NEVER see.
        insert("dB-settled", orgB, "summarize", "bandit", "posterior", "claude-sonnet-4-6",
                "[{\"arm\":\"claude-sonnet-4-6\",\"a\":1,\"b\":1}]", 0.62, Instant.now(), "{\"latency\":0.55}");
        // orgA - a cost-objective bandit decision (16 Oct 2026): logged under its tenant, no posteriors
        insert("dA-cost", orgA, "chat", "bandit", "cost", "gpt-5-mini", "[{\"arm\":\"gpt-5-mini\"}]", null, null, null);
        // a STATIC-strategy row (null tenant): the operator sees it; no tenant view ever does.
        insert("dStatic", null, null, "static", null, "claude-haiku-4-5",
                "[{\"arm\":\"claude-haiku-4-5\"}]", null, null, null);
    }

    // ── M-CROSS-ORG-ISOLATION ──────────────────────────────────────────────────────

    @Test
    void metadataFeedAndExplicitDetailPreserveTenantIsolationOnPostgres() {
        var metadata=get("tenantA","/admin/ops/decisions/page?size=1");
        assertThat(metadata.getStatusCode().value()).isEqualTo(200);
        var first=rows(metadata).getFirst();
        assertThat(first.get("posteriors")).isNull();assertThat(first.get("candidates")).isNull();
        assertThat(get("tenantA","/admin/ops/decisions/entry?id=dB-settled").getStatusCode().value()).isEqualTo(404);
        assertThat(get("tenantA","/admin/ops/decisions/entry?id=dA-settled").getBody().get("posteriors")).isNotNull();
        assertThat(get("tenantA","/admin/ops/decisions/page?size=101").getStatusCode().value()).isEqualTo(400);
    }

    @Test
    @DisplayName("M-CROSS-ORG-ISOLATION: a TENANT_ADMIN sees only their org — a foreign ?org= is ignored")
    void tenantSeesOnlyOwnOrg() {
        List<String> own = ids(rows(get("tenantA", "/admin/ops/decisions")));
        assertThat(own).containsExactlyInAnyOrder("dA-settled", "dA-pending", "dA-zero", "dA-cost");
        assertThat(own).doesNotContain("dB-settled", "dStatic");   // no cross-org, no null-tenant static

        List<String> spoofed = ids(rows(get("tenantA", "/admin/ops/decisions?org=" + orgB)));
        assertThat(spoofed).as("client-supplied foreign org must be ignored")
                .doesNotContain("dB-settled").containsExactlyInAnyOrder("dA-settled", "dA-pending", "dA-zero", "dA-cost");
    }

    @Test
    @DisplayName("16 Oct 2026: provenance=cost filters to the tenant's cost-objective decisions (it was ignored before)")
    void costProvenanceFilters() {
        assertThat(ids(rows(get("tenantA", "/admin/ops/decisions?provenance=cost")))).containsExactly("dA-cost");
        assertThat(ids(rows(get("tenantA", "/admin/ops/decisions?provenance=posterior"))))
                .doesNotContain("dA-cost");
    }

    @Test
    @DisplayName("VIEWER gets the same org-scoped read; an ADMIN reads cross-tenant and narrows with ?org=")
    void viewerScopedAdminCrossTenant() {
        assertThat(ids(rows(get("viewerA", "/admin/ops/decisions"))))
                .containsExactlyInAnyOrder("dA-settled", "dA-pending", "dA-zero", "dA-cost");

        List<String> all = ids(rows(get("admin", "/admin/ops/decisions")));
        assertThat(all).contains("dA-settled", "dB-settled", "dStatic");   // operator sees every tenant + static

        assertThat(ids(rows(get("admin", "/admin/ops/decisions?org=" + orgB)))).containsExactly("dB-settled");
    }

    @Test
    @DisplayName("a tenant on static-only routing sees an empty feed (the designed empty state), not a 500")
    void tenantWithNoBanditRowsIsEmptyNotError() {
        UUID orgC = UUID.randomUUID();
        accounts.save(new AdminAccount("tenantC", passwordEncoder.encode("pw"), Role.TENANT_ADMIN, orgC));
        ResponseEntity<Map<String, Object>> r = get("tenantC", "/admin/ops/decisions");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rows(r)).isEmpty();
    }

    // ── M-REWARD-PENDING-NOT-ZERO ───────────────────────────────────────────────────

    @Test
    @DisplayName("M-REWARD-PENDING-NOT-ZERO: pending → reward absent (null), no weights; settled-zero → 0.0 with weights")
    void pendingRewardIsNeverZero() {
        Map<String, Map<String, Object>> byId = byId(rows(get("tenantA", "/admin/ops/decisions")));

        Map<String, Object> pending = byId.get("dA-pending");
        assertThat(pending.get("reward")).as("a pending reward is ABSENT, never a 0").isNull();
        assertThat(pending.get("reward_at")).isNull();
        assertThat(pending.get("weights")).as("no weights without a settled breakdown").isNull();

        Map<String, Object> zero = byId.get("dA-zero");
        assertThat(((Number) zero.get("reward")).doubleValue()).as("a settled failure is a real 0.00").isEqualTo(0.0);
        assertThat(zero.get("reward_at")).isNotNull();
        assertThat(zero.get("weights")).as("settled rows carry the active weights (Ruling F)").isNotNull();

        Map<String, Object> settled = byId.get("dA-settled");
        assertThat(((Number) settled.get("reward")).doubleValue()).isEqualTo(0.81);
        assertThat(settled.get("candidate_count")).isEqualTo(2);
    }

    // ── M-DISCLOSE-WHEN-SAMPLED ──────────────────────────────────────────────────────

    @Test
    @DisplayName("M-DISCLOSE-WHEN-SAMPLED: the page always carries sample_rate + dropped_total")
    @SuppressWarnings("unchecked")
    void pageDisclosesSampleRate() {
        Map<String, Object> body = get("tenantA", "/admin/ops/decisions").getBody();
        Map<String, Object> disc = (Map<String, Object>) body.get("disclosures");
        assertThat(disc).isNotNull();
        assertThat(((Number) disc.get("sample_rate")).doubleValue()).isEqualTo(0.25);   // the configured rate flows through
        assertThat(disc).containsKey("dropped_total");
    }

    // ── F4 (closure batch, 18 Oct 2026): the feedback projection is ordered by revision, on PostgreSQL ────────
    // The caller's rating reaches decision_log through the reporter's queue, before the learner sees it. The learner
    // orders its own revisions; the projection must not regress to an older one either, whatever order operations
    // arrive in: a delayed retry, an older withdrawal, or a same-revision conflict.

    @Autowired dev.pointsman.gateway.routing.DecisionLogger decisionLogger;
    @Autowired dev.pointsman.gateway.routing.DecisionLogRepository decisionLogRepository;
    @Autowired com.fasterxml.jackson.databind.ObjectMapper objectMapper;
    @Autowired io.micrometer.core.instrument.MeterRegistry meterRegistry;

    private final UUID owner = UUID.randomUUID();

    private dev.pointsman.gateway.routing.bandit.RewardReporter reporter(dev.pointsman.gateway.routing.DecisionLogger log) {
        var registry = org.mockito.Mockito.mock(dev.pointsman.gateway.registry.ModelRegistry.class);
        org.mockito.Mockito.when(registry.snapshot()).thenReturn(
                new dev.pointsman.gateway.registry.RegistrySnapshot(1, Map.of(), Map.of(), Map.of(), Map.of()));
        var props = new dev.pointsman.gateway.routing.bandit.RewardProperties(2000L, 1.0, null, null, null, 0.3, null);
        return new dev.pointsman.gateway.routing.bandit.RewardReporter(
                org.mockito.Mockito.mock(dev.pointsman.gateway.routing.bandit.PolicyClient.class),
                new dev.pointsman.gateway.routing.bandit.RewardComputer(props), registry, log, props,
                java.util.Optional.empty(), dev.pointsman.gateway.observability.GatewayTracing.disabled(),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), 100, 1, 1, 1000, 15, 1000);
    }

    private dev.pointsman.gateway.routing.bandit.RewardReporter decided(String id) {
        insert(id, orgA, "chat", "bandit", "posterior", "v:m", "[]", null, null, null);
        var reporter = reporter(decisionLogger);
        reporter.reportAsync(new dev.pointsman.gateway.routing.RoutingOutcome(id, System.currentTimeMillis(), "v:m",
                        "bandit", dev.pointsman.gateway.routing.bandit.SamplingKey.compose(orgA.toString(), "chat", null),
                        "posterior", null), 120, "m", new dev.pointsman.gateway.api.dto.Usage(100, 50, 150), "stop",
                owner);
        settle(reporter);
        return reporter;
    }

    private void settle(dev.pointsman.gateway.routing.bandit.RewardReporter reporter) {
        reporter.awaitIdle(java.time.Duration.ofSeconds(5));
        decisionLogger.awaitIdle(java.time.Duration.ofSeconds(5));
    }

    private Double feedbackScore(String id) {
        return jdbc.queryForObject("select feedback_score from decision_log where decision_id = ?", Double.class, id);
    }

    private Map<String, Object> feedbackRow(String id) {
        return jdbc.queryForMap("select feedback_score, feedback_revision, feedback_state, feedback_operation "
                + "from decision_log where decision_id = ?", id);
    }

    private dev.pointsman.gateway.routing.DecisionLogger anotherInstance() {
        // a second writer over the same database: another gateway instance, or this one after a restart (its queue
        // and memory gone) - the ordering must hold in the database, not in one in-process queue
        return new dev.pointsman.gateway.routing.DecisionLogger(decisionLogRepository, objectMapper, meterRegistry,
                1.0, 1024, 1_000);
    }

    @Test
    @DisplayName("F4: the row keeps the withdrawal's revision, state and operation, and the API serves them")
    void theTombstoneKeepsItsRevisionAndTheApiServesIt() {
        var r = decided("dF4-api");
        try {
            r.reportFeedback("dF4-api", 1.0, owner, 0L, false);
            settle(r);
            r.reportFeedback("dF4-api", 0.0, owner, 1L, true);
            settle(r);
            r.reportFeedback("dF4-api", 1.0, owner, 0L, false);
            settle(r);
        } finally {
            r.stop();
        }
        Map<String, Object> row = feedbackRow("dF4-api");
        assertThat(row.get("feedback_score")).isNull();
        assertThat(row.get("feedback_state")).isEqualTo("withdrawn");
        assertThat(((Number) row.get("feedback_revision")).longValue()).isEqualTo(1L);
        assertThat((String) row.get("feedback_operation")).hasSize(64);
        Map<String, Object> entry = get("tenantA", "/admin/ops/decisions/entry?id=dF4-api").getBody();
        // the feed omits null fields: an absent feedback_score IS the withdrawn (null) score
        assertThat(entry).containsEntry("feedback_state", "withdrawn").doesNotContainKey("feedback_score");
        assertThat(((Number) entry.get("feedback_revision")).longValue()).isEqualTo(1L);
        assertThat(meterRegistry.find("gateway.decision_log.feedback").tag("outcome", "stale").counter())
                .as("the delayed retry is counted as stale, not silently dropped").isNotNull();
    }

    @Test
    @DisplayName("F4: concurrent writers on two instances, then a restarted one, never regress the row")
    void concurrentWritersAndARestartedInstanceNeverRegressTheRow() throws Exception {
        insert("dF4-race", orgA, "chat", "bandit", "posterior", "v:m", "[]", null, null, null);
        var a = anotherInstance();
        var b = anotherInstance();
        List<Integer> revisions = new java.util.ArrayList<>(java.util.stream.IntStream.range(0, 40).boxed().toList());
        java.util.Collections.shuffle(revisions, new java.util.Random(20261018L));
        var pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            var start = new java.util.concurrent.CountDownLatch(1);
            var done = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int rev : revisions) {
                done.add(pool.submit(() -> {
                    start.await();
                    // even revisions rate, odd ones withdraw; each instance writes half
                    (rev % 2 == 0 ? a : b).projectFeedback("dF4-race", rev % 4 == 0 ? 1.0 : 0.0, rev, rev % 2 == 1);
                    return null;
                }));
            }
            start.countDown();
            for (var f : done) f.get(10, java.util.concurrent.TimeUnit.SECONDS);
            a.awaitIdle(java.time.Duration.ofSeconds(10));
            b.awaitIdle(java.time.Duration.ofSeconds(10));
        } finally {
            pool.shutdownNow();
            a.stop();
            b.stop();
        }
        Map<String, Object> row = feedbackRow("dF4-race");
        assertThat(((Number) row.get("feedback_revision")).longValue()).as("the highest revision wins").isEqualTo(39L);
        assertThat(row.get("feedback_state")).isEqualTo("withdrawn");
        var restarted = anotherInstance();
        try {
            restarted.projectFeedback("dF4-race", 1.0, 12L, false);   // a replay after a restart
            restarted.awaitIdle(java.time.Duration.ofSeconds(5));
        } finally {
            restarted.stop();
        }
        assertThat(((Number) feedbackRow("dF4-race").get("feedback_revision")).longValue()).isEqualTo(39L);
        assertThat(feedbackRow("dF4-race").get("feedback_score")).isNull();
    }

    @Test
    @DisplayName("F4: by signed envelope on an instance that did not decide, the same ordering holds")
    void anEnvelopeRatingOnAnotherInstanceIsOrderedTheSame() {
        insert("dF4-envelope", orgA, "chat", "bandit", "posterior", "v:m", "[]", null, null, null);
        var seal = new dev.pointsman.gateway.routing.bandit.DecisionEnvelopeSeal("closure-f4-test-pepper", 15);
        var deciding = reporter(null);
        deciding.setEnvelopeSeal(seal);
        String receipt = deciding.sealDecision(new dev.pointsman.gateway.routing.RoutingOutcome("dF4-envelope",
                System.currentTimeMillis(), "v:m", "bandit",
                dev.pointsman.gateway.routing.bandit.SamplingKey.compose(orgA.toString(), "chat", null), "posterior",
                null), owner).orElseThrow();
        deciding.stop();
        var other = reporter(decisionLogger);   // an empty memo: correlation is by the envelope alone
        other.setEnvelopeSeal(seal);
        try {
            assertThat(other.reportFeedback(receipt, 1.0, owner, 2L, false)).isTrue();
            settle(other);
            assertThat(other.reportFeedback(receipt, 0.0, owner, 1L, true)).isTrue();   // older, delayed
            settle(other);
        } finally {
            other.stop();
        }
        Map<String, Object> row = feedbackRow("dF4-envelope");
        assertThat(row.get("feedback_score")).isEqualTo(1.0);
        assertThat(row.get("feedback_state")).isEqualTo("rated");
        assertThat(((Number) row.get("feedback_revision")).longValue()).isEqualTo(2L);
    }

    @Test
    @DisplayName("F4: a rating recorded before revisions were kept stays unlabelled, and any revision supersedes it")
    void aLegacyRatingIsNeverRelabelledAndIsSuperseded() {
        insert("dF4-legacy", orgA, "chat", "bandit", "posterior", "v:m", "[]", null, null, null);
        jdbc.update("update decision_log set feedback_score = 1.0 where decision_id = 'dF4-legacy'");
        Map<String, Object> before = get("tenantA", "/admin/ops/decisions/entry?id=dF4-legacy").getBody();
        assertThat(before).as("no revision or state is invented for a legacy value")
                .doesNotContainKeys("feedback_revision", "feedback_state");
        assertThat(((Number) before.get("feedback_score")).doubleValue()).isEqualTo(1.0);
        decisionLogger.projectFeedback("dF4-legacy", null, 0L, true);
        decisionLogger.awaitIdle(java.time.Duration.ofSeconds(5));
        assertThat(feedbackRow("dF4-legacy")).containsEntry("feedback_state", "withdrawn").containsEntry("feedback_score", null);
    }

    @Test
    @DisplayName("F4: rating r0, withdrawal r1, then a delayed retry of r0 - the durable row stays withdrawn")
    void aDelayedOldRatingNeverOverwritesANewerWithdrawal() {
        var r = decided("dF4-retry");
        try {
            r.reportFeedback("dF4-retry", 1.0, owner, 0L, false);
            settle(r);
            r.reportFeedback("dF4-retry", 0.0, owner, 1L, true);
            settle(r);
            assertThat(feedbackScore("dF4-retry")).as("the in-order withdrawal clears the rating").isNull();
            r.reportFeedback("dF4-retry", 1.0, owner, 0L, false);   // the delayed retry of the older rating
            settle(r);
            assertThat(feedbackScore("dF4-retry")).as("an older revision never replaces the withdrawal").isNull();
            assertThat(feedbackRow("dF4-retry")).containsEntry("feedback_state", "withdrawn");
        } finally {
            r.stop();
        }
    }

    @Test
    @DisplayName("F4: a new rating followed by an older withdrawal - the new rating remains")
    void anOlderWithdrawalNeverClearsANewerRating() {
        var r = decided("dF4-old-withdrawal");
        try {
            r.reportFeedback("dF4-old-withdrawal", 1.0, owner, 2L, false);
            settle(r);
            r.reportFeedback("dF4-old-withdrawal", 0.0, owner, 1L, true);   // older, delayed
            settle(r);
            assertThat(feedbackScore("dF4-old-withdrawal")).isEqualTo(1.0);
            assertThat(feedbackRow("dF4-old-withdrawal")).containsEntry("feedback_state", "rated");
            assertThat(((Number) feedbackRow("dF4-old-withdrawal").get("feedback_revision")).longValue()).isEqualTo(2L);
        } finally {
            r.stop();
        }
    }

    @Test
    @DisplayName("F4: the same revision with the same payload is an idempotent retry")
    void aSameRevisionRetryIsIdempotent() {
        var r = decided("dF4-dup");
        try {
            r.reportFeedback("dF4-dup", 1.0, owner, 0L, false);
            r.reportFeedback("dF4-dup", 1.0, owner, 0L, false);
            settle(r);
            assertThat(feedbackScore("dF4-dup")).isEqualTo(1.0);
            assertThat(meterRegistry.find("gateway.decision_log.feedback").tag("outcome", "duplicate").counter())
                    .as("the retry is recognised as the same operation").isNotNull();
        } finally {
            r.stop();
        }
    }

    @Test
    @DisplayName("F4: the same revision with a conflicting payload never mutates the row")
    void aConflictingSameRevisionPayloadNeverMutates() {
        var r = decided("dF4-conflict");
        try {
            r.reportFeedback("dF4-conflict", 1.0, owner, 0L, false);
            settle(r);
            r.reportFeedback("dF4-conflict", 0.0, owner, 0L, false);   // revision 0 again, the opposite rating
            settle(r);
            assertThat(feedbackScore("dF4-conflict")).as("the learner refuses it as a conflict; so does the log")
                    .isEqualTo(1.0);
            assertThat(meterRegistry.find("gateway.decision_log.feedback").tag("outcome", "conflict").counter())
                    .as("a same-revision conflict is told apart from a retry").isNotNull();
        } finally {
            r.stop();
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────

    private void insert(String decisionId, UUID tenant, String taskType, String strategy, String provenance,
                        String action, String posteriors, Double reward, Instant rewardAt, String components) {
        jdbc.update("insert into decision_log (decision_id, ts, tenant, task_type, strategy, provenance, "
                        + "action, candidates, propensity, posteriors, params_version, reward, reward_at, "
                        + "reward_components) values (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                decisionId, Timestamp.from(Instant.now()), tenant == null ? null : tenant.toString(), taskType,
                strategy, provenance, action, posteriors, null, posteriors, 412L, reward,
                rewardAt == null ? null : Timestamp.from(rewardAt), components);
    }

    private ResponseEntity<Map<String, Object>> get(String user, String path) {
        return rest.withBasicAuth(user, "pw").exchange(url(path), HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() { });
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(ResponseEntity<Map<String, Object>> r) {
        return (List<Map<String, Object>>) r.getBody().get("items");
    }

    private static List<String> ids(List<Map<String, Object>> rows) {
        return rows.stream().map(m -> (String) m.get("decision_id")).toList();
    }

    private static Map<String, Map<String, Object>> byId(List<Map<String, Object>> rows) {
        return rows.stream().collect(java.util.stream.Collectors.toMap(
                m -> (String) m.get("decision_id"), m -> m));
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }
}
