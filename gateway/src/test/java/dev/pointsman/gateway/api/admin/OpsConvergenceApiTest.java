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
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.offset;

/**
 * P6c — {@code GET /admin/ops/convergence}, the time-bucket aggregate over {@code decision_log}.
 * Full-stack on Testcontainers Postgres (native SQL over a migration-defined table — the H2 fast
 * path can't serve it). Seeds rows directly via JDBC, the DecisionLogger wire shape. Pins:
 *
 * <ul>
 *   <li><b>M-CROSS-ORG-ISOLATION</b> — a tenant aggregates only its own org's rows; a client
 *       {@code ?org=} at a foreign org is ignored for non-ADMIN. Mutation: honor the client org →
 *       foreign buckets appear → red.</li>
 *   <li><b>M-MEAN-OVER-SETTLED-ONLY</b> — the honesty core: {@code mean_reward} is over settled rows
 *       only, {@code pending} is surfaced beside it, and an all-pending bucket carries a null mean,
 *       never a fabricated one. Mutation: fold pending rows in as reward 0 → the mean shifts → red.</li>
 *   <li><b>M-DISCLOSE-WHEN-SAMPLED</b> — the page always carries sample_rate + dropped_total
 *       (0.25 configured here). Mutation: drop the disclosures block → red.</li>
 *   <li><b>M-NO-REGRET</b> (Ruling E) — no field named regret anywhere in the response body.
 *       Mutation: add one → red.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"pointsman.test.context-fork=ops-convergence", "pointsman.decision-log.sample-rate=0.25"})
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
class OpsConvergenceApiTest {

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

        Instant today = Instant.now().minus(2, ChronoUnit.HOURS);       // safely inside "today"
        Instant lastWeek = Instant.now().minus(6, ChronoUnit.DAYS);

        // orgA / code / sonnet, TODAY's bucket: two SETTLED (0.8, 1.0 → mean 0.9) + three PENDING.
        insert("a1", orgA, "code", "bandit", "posterior", "claude-sonnet-4-6", today, 0.8, true);
        insert("a2", orgA, "code", "bandit", "posterior", "claude-sonnet-4-6", today, 1.0, true);
        insert("a3", orgA, "code", "bandit", "exploration_floor", "claude-sonnet-4-6", today, null, false);
        insert("a4", orgA, "code", "bandit", "posterior", "claude-sonnet-4-6", today, null, false);
        insert("a5", orgA, "code", "bandit", "uniform_prior", "claude-sonnet-4-6", today, null, false);
        // orgA / code / gpt-4o, LAST WEEK's bucket: ALL pending → mean must be null.
        insert("a6", orgA, "code", "bandit", "posterior", "gpt-4o", lastWeek, null, false);
        insert("a7", orgA, "code", "bandit", "posterior", "gpt-4o", lastWeek, null, false);
        // orgA LinTS row — aggregated uniformly, no special-casing.
        insert("a8", orgA, "chat", "lints", "posterior", "claude-opus-4-8", today, 0.6, true);
        // orgA STATIC row — must be EXCLUDED (not learning-routed traffic).
        insert("a9", orgA, "code", "static", null, "claude-haiku-4-5", today, null, false);
        // orgB — the foreign rows tenantA must never aggregate.
        insert("b1", orgB, "code", "bandit", "posterior", "claude-haiku-4-5", today, 0.5, true);
    }

    @Test
    @SuppressWarnings("unchecked")
    void pagedAggregateHasScopedCountsLiteralSearchAndStablePages() {
        for (int i=0;i<60;i++) insert("scale-"+i,orgA,"scale","bandit","posterior","model-"+String.format("%03d",i),Instant.now().minusSeconds(600),0.5,true);
        var first=get("tenantA","/admin/ops/convergence/page?days=12&size=25&search=scale").getBody();
        assertThat(((Number)first.get("total")).intValue()).isEqualTo(60);
        assertThat((List<?>)first.get("items")).hasSize(25);
        var last=get("tenantA","/admin/ops/convergence/page?days=12&page=2&size=25&search=scale&org="+orgB).getBody();
        assertThat((List<?>)last.get("items")).hasSize(10);
        assertThat((List<?>)get("tenantA","/admin/ops/convergence/page?search=_%").getBody().get("items")).isEmpty();
        assertThat(get("tenantA","/admin/ops/convergence/page?size=101").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ── M-CROSS-ORG-ISOLATION ──────────────────────────────────────────────────────

    @Test
    @DisplayName("M-CROSS-ORG-ISOLATION: a tenant aggregates only its own org — a foreign ?org= is ignored")
    void tenantAggregatesOnlyOwnOrg() {
        List<Map<String, Object>> own = items(get("tenantA", "/admin/ops/convergence?days=12"));
        assertThat(own).isNotEmpty();
        assertThat(arms(own)).doesNotContain("claude-haiku-4-5");   // orgB's arm (and the static row's)

        List<Map<String, Object>> spoofed = items(get("tenantA", "/admin/ops/convergence?days=12&org=" + orgB));
        assertThat(arms(spoofed)).as("client-supplied foreign org must be ignored")
                .doesNotContain("claude-haiku-4-5");
        assertThat(spoofed).hasSameSizeAs(own);

        List<Map<String, Object>> admin = items(get("admin", "/admin/ops/convergence?days=12"));
        assertThat(arms(admin)).contains("claude-haiku-4-5");        // operator sees orgB
        List<Map<String, Object>> justB = items(get("admin", "/admin/ops/convergence?days=12&org=" + orgB));
        assertThat(arms(justB)).containsExactly("claude-haiku-4-5");
    }

    // ── M-MEAN-OVER-SETTLED-ONLY ────────────────────────────────────────────────────

    @Test
    @DisplayName("M-MEAN-OVER-SETTLED-ONLY: mean over settled rows only, pending surfaced, all-pending bucket → null mean")
    void meanIsOverSettledOnly() {
        List<Map<String, Object>> rows = items(get("tenantA", "/admin/ops/convergence?days=12"));

        Map<String, Object> sonnetToday = rows.stream()
                .filter(r -> "claude-sonnet-4-6".equals(r.get("arm"))).findFirst().orElseThrow();
        assertThat(((Number) sonnetToday.get("decisions")).longValue()).isEqualTo(5);
        assertThat(((Number) sonnetToday.get("settled")).longValue()).isEqualTo(2);
        assertThat(((Number) sonnetToday.get("pending")).longValue()).isEqualTo(3);
        assertThat(((Number) sonnetToday.get("mean_reward")).doubleValue())
                .as("mean of the two SETTLED rewards (0.8, 1.0) — pending rows must not drag it")
                .isCloseTo(0.9, offset(1e-9));

        Map<String, Object> gptLastWeek = rows.stream()
                .filter(r -> "gpt-4o".equals(r.get("arm"))).findFirst().orElseThrow();
        assertThat(((Number) gptLastWeek.get("pending")).longValue()).isEqualTo(2);
        assertThat(gptLastWeek.get("mean_reward"))
                .as("an all-pending bucket has NO mean — null, never a fabricated number").isNull();
    }

    @Test
    @DisplayName("provenance mix is counted; LinTS aggregates uniformly; static rows are excluded")
    void provenanceMixAndScope() {
        List<Map<String, Object>> rows = items(get("tenantA", "/admin/ops/convergence?days=12"));

        Map<String, Object> sonnetToday = rows.stream()
                .filter(r -> "claude-sonnet-4-6".equals(r.get("arm"))).findFirst().orElseThrow();
        assertThat(((Number) sonnetToday.get("exploit")).longValue()).isEqualTo(3);
        assertThat(((Number) sonnetToday.get("explore")).longValue()).isEqualTo(1);
        assertThat(((Number) sonnetToday.get("cold_start")).longValue()).isEqualTo(1);

        assertThat(rows.stream().filter(r -> "claude-opus-4-8".equals(r.get("arm"))).count())
                .as("the LinTS decision aggregates like any other").isEqualTo(1);
        assertThat(arms(rows)).as("the static row is not learning-routed traffic")
                .doesNotContain("claude-haiku-4-5");
    }

    // ── granularity is server-computed ──────────────────────────────────────────────

    @Test
    @DisplayName("granularity is server-computed from the range: ≤2 days hourly, above daily; range clamped to 30")
    void granularityIsServerComputed() {
        assertThat(get("tenantA", "/admin/ops/convergence?days=1").getBody().get("granularity")).isEqualTo("hour");
        assertThat(get("tenantA", "/admin/ops/convergence?days=12").getBody().get("granularity")).isEqualTo("day");
        Map<String, Object> clamped = get("tenantA", "/admin/ops/convergence?days=999").getBody();
        assertThat(clamped.get("range_days")).isEqualTo(30);
        assertThat(clamped.get("granularity")).isEqualTo("day");
    }

    // ── M-DISCLOSE-WHEN-SAMPLED + M-NO-REGRET ───────────────────────────────────────

    @Test
    @DisplayName("M-DISCLOSE-WHEN-SAMPLED: the response carries sample_rate + dropped_total")
    @SuppressWarnings("unchecked")
    void disclosuresPresent() {
        Map<String, Object> disc = (Map<String, Object>)
                get("tenantA", "/admin/ops/convergence?days=12").getBody().get("disclosures");
        assertThat(disc).isNotNull();
        assertThat(((Number) disc.get("sample_rate")).doubleValue()).isEqualTo(0.25);
        assertThat(disc).containsKey("dropped_total");
    }

    @Test
    @DisplayName("M-NO-REGRET: no field named regret anywhere in the response (Ruling E)")
    void noRegretAnywhere() {
        ResponseEntity<String> raw = rest.withBasicAuth("tenantA", "pw")
                .getForEntity(url("/admin/ops/convergence?days=12"), String.class);
        assertThat(raw.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(raw.getBody().toLowerCase()).doesNotContain("regret");
    }

    @Test
    @DisplayName("a tenant with zero bandit-routed rows gets 200 + empty items (the designed empty state)")
    void staticTenantIsEmptyNotError() {
        UUID orgC = UUID.randomUUID();
        accounts.save(new AdminAccount("tenantC", passwordEncoder.encode("pw"), Role.TENANT_ADMIN, orgC));
        ResponseEntity<Map<String, Object>> r = get("tenantC", "/admin/ops/convergence?days=12");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(items(r)).isEmpty();
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────

    private void insert(String id, UUID tenant, String taskType, String strategy, String provenance,
                        String action, Instant ts, Double reward, boolean settled) {
        jdbc.update("insert into decision_log (decision_id, ts, tenant, task_type, strategy, provenance, "
                        + "action, candidates, reward, reward_at) values (?,?,?,?,?,?,?,?,?,?)",
                id, Timestamp.from(ts), tenant.toString(), taskType, strategy, provenance, action,
                "[]", reward, settled ? Timestamp.from(Instant.now()) : null);
    }

    private ResponseEntity<Map<String, Object>> get(String user, String path) {
        return rest.withBasicAuth(user, "pw").exchange(url(path), HttpMethod.GET, null,
                new ParameterizedTypeReference<Map<String, Object>>() { });
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(ResponseEntity<Map<String, Object>> r) {
        return (List<Map<String, Object>>) r.getBody().get("items");
    }

    private static List<String> arms(List<Map<String, Object>> rows) {
        return rows.stream().map(m -> (String) m.get("arm")).distinct().toList();
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }
}
