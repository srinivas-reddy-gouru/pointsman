package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.identity.OrganizationRepository;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import dev.pointsman.gateway.tenancy.UsageEvent;
import dev.pointsman.gateway.tenancy.UsageEventRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.offset;

/**
 * Phase B — {@code /admin/observe/analytics/*}: the aggregation plane's honest-data rules,
 * each with its named mutation:
 * <ul>
 *   <li><b>M-AGG-LEAK</b> (the load-bearing one): drop the {@code org_id} predicate from an
 *       aggregation → foreign rows INFLATE the sums → the own-org totals assertion reddens.
 *       Aggregates leak as badly as lists — worse, invisibly.</li>
 *   <li><b>M-DILUTE</b>: include failure rows in a token average → their truthful zeros dilute
 *       it → the success-only average assertion reddens.</li>
 *   <li><b>M-COALESCE</b>: coalesce NULL latencies to 0 → pre-V14 rows drag the mean down →
 *       the NULL-excluded latency assertion reddens.</li>
 * </ul>
 * The SQL runs identically on the test H2 (2.3.232, PostgreSQL mode — date_trunc / FILTER /
 * percentile_cont all probed) and live Postgres (the stated live-pass deliverable).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=observe-analytics")
@ActiveProfiles("test")
class ObserveAnalyticsApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository users;
    @Autowired OrganizationRepository orgs;
    @Autowired UsageEventRepository usageEvents;
    @Autowired org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;
    @Autowired dev.pointsman.gateway.registry.ModelRegistry registry;

    private UUID orgA;
    private UUID orgB;

    @BeforeEach
    void seed() {
        usageEvents.deleteAll();
        users.deleteAll();
        users.save(new AdminAccount("admin", passwordEncoder.encode("Fixture-pw-password"), Role.ADMIN));

        orgA = org("Analytics A");
        orgB = org("Analytics B");
        mintTenantAdmin("ta-a", orgA);

        // org A: 2 successes (100 + 200 tokens, $0.01 + $0.02, latency 100/300),
        //        1 failure (0 tokens, $0, latency 8), 1 pre-V14-style success (latency NULL),
        //        1 cache hit (50 tokens, $0, latency 5)
        save(orgA, "gpt-4o", 100, new BigDecimal("0.010000"), false, 200, null, 100L);
        save(orgA, "gpt-4o", 200, new BigDecimal("0.020000"), false, 200, null, 300L);
        save(orgA, "gpt-4o", 0, BigDecimal.ZERO, false, 429, "rate_limit_exceeded", 8L);
        save(orgA, "gpt-4o", 300, new BigDecimal("0.030000"), false, 200, null, null);
        save(orgA, "gpt-4o-mini", 50, BigDecimal.ZERO, true, 200, null, 5L);   // priced in the seed registry
        save(orgA, "unpriced-model-x", 40, BigDecimal.ZERO, true, 200, null, 6L); // NOT in the registry

        // org B: big numbers that would VISIBLY inflate A's aggregates if the boundary leaked
        for (int i = 0; i < 10; i++) {
            save(orgB, "claude-sonnet", 10_000, new BigDecimal("9.000000"), false, 200, null, 9_000L);
        }

        // PRIOR window (B.1): org A had 2 requests ~30h ago; org B had 20 — the delta baseline
        // must count A's 2, never B's 20 (M-AGG-LEAK's prior-window extension).
        saveAt(orgA, "gpt-4o", 80, new BigDecimal("0.008000"), 200, hoursAgo(30));
        saveAt(orgA, "gpt-4o", 90, new BigDecimal("0.009000"), 200, hoursAgo(31));
        for (int i = 0; i < 20; i++) {
            saveAt(orgB, "claude-sonnet", 5_000, new BigDecimal("4.000000"), 200, hoursAgo(30));
        }
    }

    // ── the load-bearing one ───────────────────────────────────────────────────

    @Test
    @DisplayName("tenant isolation on AGGREGATES: a TENANT_ADMIN's totals cover ONLY their org (M-AGG-LEAK's target)")
    void aggregatesAreTenantIsolated() {
        Map<String, Object> body = get("ta-a", "/admin/observe/analytics/overview?org=" + orgA);
        Map<String, Object> totals = (Map<String, Object>) body.get("totals");

        assertThat(((Number) totals.get("requests")).longValue())
                .as("6 own rows — org B's 10 must not inflate this").isEqualTo(6);
        assertThat(new BigDecimal(String.valueOf(totals.get("spend"))))
                .as("own spend only — org B's $90 must not leak in").isEqualByComparingTo("0.06");

        // B.1: the prior window (the delta baseline) is org-scoped too — a leaked prior
        // corrupts every delta silently. A's prior: exactly the 2 rows seeded ~30h ago.
        Map<String, Object> prior = (Map<String, Object>) body.get("prior_totals");
        assertThat(prior).as("prior window exists (A had traffic 30h ago)").isNotNull();
        assertThat(((Number) prior.get("requests")).longValue())
                .as("A's 2 prior rows — org B's 20 must not corrupt the baseline").isEqualTo(2);

        // and the path contract: a foreign ?org= is 403 (the /admin/usage rule)
        assertThat(rest.withBasicAuth("ta-a", "Fixture-pw-password")
                .getForEntity(url("/admin/observe/analytics/overview?org=" + orgB), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ── honest-data rules ──────────────────────────────────────────────────────

    @Test
    @DisplayName("success-only money/tokens: the failure's truthful zeros never dilute (M-DILUTE's target)")
    void tokenAveragesAreSuccessOnly() {
        List<Map<String, Object>> rows = getList("ta-a",
                "/admin/observe/analytics/groupby?org=" + orgA + "&dimension=model");
        Map<String, Object> gpt4o = rows.stream()
                .filter(r -> "gpt-4o".equals(r.get("value"))).findFirst().orElseThrow();

        // successes: 100, 200, 300 → avg 200. WITH the failure's 0 it would be 150 (diluted).
        assertThat(((Number) gpt4o.get("avg_tokens")).doubleValue()).isEqualTo(200.0, offset(0.01));
        assertThat(((Number) gpt4o.get("requests")).longValue()).as("counts DO include failures").isEqualTo(4);
        assertThat(((Number) gpt4o.get("failures")).longValue()).isEqualTo(1);
    }

    @Test
    @DisplayName("NULL latency (pre-V14) is EXCLUDED, never zero (M-COALESCE's target)")
    void nullLatencyNeverCountsAsZero() {
        Map<String, Object> totals = (Map<String, Object>)
                get("ta-a", "/admin/observe/analytics/overview?org=" + orgA).get("totals");
        // non-null latencies: 100, 300, 8, 5, 6 → mean 83.8. Coalescing the NULL row to 0
        // would drag it to 69.83 — the mutation's visible signature.
        assertThat(((Number) totals.get("mean_latency_ms")).doubleValue()).isEqualTo(83.8, offset(0.01));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("B.1 latency band: per-BUCKET mean AND p50 obey the same NULL-excluded rule as the totals")
    void bucketLatencyExcludesNullToo() {
        // The series carries mean/p50/p95 per bucket for the latency band. Same honesty rule:
        // the pre-V14 NULL row is a GAP in the bucket, never a zero that drags the lines down.
        List<Map<String, Object>> series = (List<Map<String, Object>>)
                get("ta-a", "/admin/observe/analytics/overview?org=" + orgA).get("series");
        double mean = series.stream()
                .map(pt -> pt.get("mean_latency_ms")).filter(java.util.Objects::nonNull)
                .mapToDouble(v -> ((Number) v).doubleValue()).max().orElseThrow();
        assertThat(mean).as("bucket mean over 100,300,8,5,6 — the NULL row is absent, not 0")
                .isEqualTo(83.8, offset(0.01));
        // p50 over {5,6,8,100,300} = 8. Coalescing the NULL row to 0 → {0,5,6,8,100,300} → 7.
        double p50 = series.stream()
                .map(pt -> pt.get("p50_latency_ms")).filter(java.util.Objects::nonNull)
                .mapToDouble(v -> ((Number) v).doubleValue()).max().orElseThrow();
        assertThat(p50).as("bucket p50 — the NULL row is absent, not a zero (M-COALESCE-BUCKET's p50 arm)")
                .isEqualTo(8.0, offset(0.01));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("B.1 tokens panel: the per-bucket IN/OUT split is SUCCESS-ONLY, like every money/token sum")
    void bucketTokenSplitIsSuccessOnly() {
        List<Map<String, Object>> series = (List<Map<String, Object>>)
                get("ta-a", "/admin/observe/analytics/overview?org=" + orgA).get("series");
        long prompt = series.stream().mapToLong(pt -> ((Number) pt.get("prompt_tokens")).longValue()).sum();
        long completion = series.stream().mapToLong(pt -> ((Number) pt.get("completion_tokens")).longValue()).sum();
        // the seeded split writes half/half per row; the 429 failure's tokens must not appear
        Map<String, Object> totals = (Map<String, Object>)
                get("ta-a", "/admin/observe/analytics/overview?org=" + orgA).get("totals");
        assertThat(prompt + completion).as("bucket split sums to the success-only total")
                .isEqualTo(((Number) totals.get("tokens")).longValue());
        assertThat(prompt).isGreaterThan(0);
        assertThat(completion).isGreaterThan(0);
    }

    @Test
    @DisplayName("cache economics: hit/miss, the latency delta, and the estimate — priced models compute, unpriced contribute 0")
    void cacheEconomics() {
        Map<String, Object> cache = get("ta-a", "/admin/observe/analytics/cache?org=" + orgA);
        assertThat(((Number) cache.get("hits")).longValue()).isEqualTo(2);
        assertThat(((Number) cache.get("misses")).longValue()).as("successful provider calls").isEqualTo(3);
        assertThat(((Number) cache.get("hit_mean_latency_ms")).doubleValue()).isEqualTo(5.5, offset(0.01));
        // the estimate: gpt-4o-mini IS priced in the seeded registry → its 50 hit tokens compute
        // a real (small, positive) dollar figure; unpriced-model-x contributes NOTHING (never
        // invented). So: strictly positive, and exactly the priced model's contribution.
        BigDecimal saved = new BigDecimal(String.valueOf(cache.get("saved_estimate_usd")));
        assertThat(saved).isGreaterThan(BigDecimal.ZERO);
        // remove the priced hit's contribution and nothing is left — the unpriced hit added 0
        assertThat(saved).isEqualByComparingTo(expectedSavedForGpt4oMini());
    }

    /** 25 prompt + 25 completion tokens (the save() split of 50) at the seeded registry prices. */
    private BigDecimal expectedSavedForGpt4oMini(
    ) {
        var entry = registry.snapshot().models().get("gpt-4o-mini");
        return new BigDecimal(25).multiply(entry.inputPer1k())
                .add(new BigDecimal(25).multiply(entry.outputPer1k()))
                .divide(new BigDecimal(1000), 6, java.math.RoundingMode.HALF_UP);
    }

    @Test
    @DisplayName("errors: the breakdown carries the grammar and only failures")
    void errorBreakdown() {
        Map<String, Object> errors = get("ta-a", "/admin/observe/analytics/errors?org=" + orgA);
        List<Map<String, Object>> byType = (List<Map<String, Object>>) errors.get("by_type");
        assertThat(byType).hasSize(1);
        assertThat(byType.get(0).get("key")).isEqualTo("rate_limit_exceeded");
        assertThat(((Number) byType.get(0).get("count")).longValue()).isEqualTo(1);
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private String url(String p) {
        return "http://localhost:" + port + p;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> get(String user, String path) {
        var res = rest.withBasicAuth(user, "Fixture-pw-password").getForEntity(url(path), Map.class);
        assertThat(res.getStatusCode()).as("GET %s → %s", path, res.getBody()).isEqualTo(HttpStatus.OK);
        return res.getBody();
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> getList(String user, String path) {
        var res = rest.withBasicAuth(user, "Fixture-pw-password").getForEntity(url(path), List.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        return res.getBody();
    }

    private UUID org(String name) {
        return UUID.fromString((String) rest.withBasicAuth("admin", "Fixture-pw-password").postForEntity(
                url("/admin/organizations"), Map.of("name", name), Map.class).getBody().get("id"));
    }

    private void mintTenantAdmin(String username, UUID org) {
        rest.withBasicAuth("admin", "Fixture-pw-password").postForEntity(url("/admin/users"),
                Map.of("username", username, "password", "Fixture-pw-password",
                        "role", "TENANT_ADMIN", "org_id", org.toString()), Map.class);
    }

    private void save(UUID org, String model, int tokens, BigDecimal cost, boolean hit,
                      int status, String errorType, Long latencyMs) {
        usageEvents.save(new UsageEvent(org, null, null, UUID.randomUUID(), model, "openai",
                tokens / 2, tokens - tokens / 2, tokens, cost, hit, null,
                status, errorType, latencyMs));
    }

    private static java.time.Instant hoursAgo(int h) {
        return java.time.Instant.now().minus(h, java.time.temporal.ChronoUnit.HOURS);
    }

    /** A row back-dated into the PRIOR window (created_at is normally now(); set via reflection —
     *  the column is updatable=false by design, so the test writes the field pre-persist). */
    private void saveAt(UUID org, String model, int tokens, BigDecimal cost, int status,
                        java.time.Instant at) {
        UsageEvent e = new UsageEvent(org, null, null, UUID.randomUUID(), model, "openai",
                tokens / 2, tokens - tokens / 2, tokens, cost, false, null, status, null, 100L);
        try {
            var f = UsageEvent.class.getDeclaredField("createdAt");
            f.setAccessible(true);
            f.set(e, at);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException(ex);
        }
        usageEvents.save(e);
    }
}
