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
