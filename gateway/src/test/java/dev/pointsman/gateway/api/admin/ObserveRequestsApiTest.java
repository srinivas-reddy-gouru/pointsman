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
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P4a — {@code /admin/observe/requests}: the ledger-backed read plane's SECURITY and correctness.
 *
 * <p>The load-bearing property is tenant isolation on BOTH endpoints — these are the first read
 * endpoints over per-request data, and a scoping miss leaks one tenant's traffic patterns to
 * another (the read-side analogue of the hole P1a closed on the write side):
 * <ul>
 *   <li>list: a TENANT_ADMIN asking for a foreign {@code ?org=} → 403 (the /admin/usage
 *       contract), and their own-org list contains ONLY their org's rows;</li>
 *   <li>detail: a foreign row id → 404 byte-identical to a missing id (anti-probing).</li>
 * </ul>
 *
 * <p>Mutations (cp-snapshot, each proven red):
 * <ul>
 *   <li>M-LIST-LEAK: drop {@code u.orgId = :orgId} from the repository query → the
 *       own-org-only assertion reddens (foreign rows leak into the page);</li>
 *   <li>M-DETAIL-LEAK: drop {@code requireVisibleToPrincipal} → the foreign-detail-404
 *       assertion reddens (cross-tenant read succeeds).</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class ObserveRequestsApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository users;
    @Autowired OrganizationRepository orgs;
    @Autowired UsageEventRepository usageEvents;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired dev.pointsman.gateway.tenancy.ProviderDispatchRepository dispatches;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    private UUID orgA;
    private UUID orgB;
    private long rowA1;   // orgA, gpt-4o, cache miss
    private long rowA2;   // orgA, gpt-4o-mini, cache HIT
    private long rowB1;   // orgB — must NEVER be visible to orgA's tenant admin

    @BeforeEach
    void seed() {
        dispatches.deleteAll();
        usageEvents.deleteAll();
        users.deleteAll();
        users.save(new AdminAccount("admin", passwordEncoder.encode("Fixture-pw-password"), Role.ADMIN));

        orgA = orgId("Observe Org A");
        orgB = orgId("Observe Org B");
        mintTenantAdmin("ta-a", orgA);
        mintTenantAdmin("ta-b", orgB);

        rowA1 = save(orgA, "gpt-4o", "openai", 100, 50, new BigDecimal("0.001500"), false, "trace-a1");
        rowA2 = save(orgA, "gpt-4o-mini", "openai", 10, 5, BigDecimal.ZERO, true, null);
        rowB1 = save(orgB, "claude-sonnet", "anthropic", 20, 10, new BigDecimal("0.000900"), false, "trace-b1");
    }

    // ── tenant isolation (the load-bearing pair) ───────────────────────────────

    @Test
    @DisplayName("list — a TENANT_ADMIN's page contains ONLY their org's rows; a foreign ?org= is 403")
    void listIsTenantIsolated() {
        // own org: both A rows, never the B row
        Map<String, Object> body = as("ta-a").getForEntity(
                url("/admin/observe/requests?org=" + orgA), Map.class).getBody();
        List<Map<String, Object>> items = items(body);
        assertThat(items).hasSize(2);
        assertThat(items).allSatisfy(i ->
                assertThat(i.get("org_id")).as("every row belongs to the caller's org").isEqualTo(orgA.toString()));
        assertThat(items).noneSatisfy(i -> assertThat(i.get("model")).isEqualTo("claude-sonnet"));

        // a foreign org param: the /admin/usage contract — forbidden outright
        assertThat(as("ta-a").getForEntity(url("/admin/observe/requests?org=" + orgB), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("detail — a foreign row id is a 404 BYTE-IDENTICAL to a missing id (anti-probing)")
    void detailIsTenantIsolatedWithIdenticalNotFound() {
        // own row: readable, real fields
        ResponseEntity<Map> own = as("ta-a").getForEntity(url("/admin/observe/requests/" + rowA1), Map.class);
        assertThat(own.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(own.getBody().get("model")).isEqualTo("gpt-4o");

        // foreign row vs missing row: SAME status, SAME error shape (modulo the probed id)
        ResponseEntity<String> foreign = as("ta-a").getForEntity(url("/admin/observe/requests/" + rowB1), String.class);
        ResponseEntity<String> missing = as("ta-a").getForEntity(url("/admin/observe/requests/999999999"), String.class);
        assertThat(foreign.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(normalize(foreign.getBody(), rowB1))
                .as("foreign and missing must be indistinguishable")
                .isEqualTo(normalize(missing.getBody(), 999999999L));
    }

    @Test
    @DisplayName("ADMIN reads any org's list and any row's detail")
    void adminReadsAcrossOrgs() {
        assertThat(items(as("admin").getForEntity(
                url("/admin/observe/requests?org=" + orgB), Map.class).getBody())).hasSize(1);
        assertThat(as("admin").getForEntity(url("/admin/observe/requests/" + rowB1), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // ── correctness ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("list is newest-first and the entry carries the real ledger fields (trace null stays null)")
    void listShapeAndOrder() {
        List<Map<String, Object>> items = items(as("ta-a").getForEntity(
                url("/admin/observe/requests?org=" + orgA), Map.class).getBody());
        // rowA2 was saved last → first
        assertThat(items.get(0).get("model")).isEqualTo("gpt-4o-mini");
        assertThat(items.get(0).get("cache_hit")).isEqualTo(true);
        assertThat(items.get(0).get("trace_id")).as("tracing was off — null, never invented").isNull();
        assertThat(items.get(1).get("trace_id")).isEqualTo("trace-a1");
        assertThat(items.get(1).get("total_tokens")).isEqualTo(150);
        assertThat(new BigDecimal(String.valueOf(items.get(1).get("cost_usd"))))
                .isEqualByComparingTo("0.0015");
    }

    @Test
    @DisplayName("filters — model and cache_hit narrow the page; each rides the org boundary")
    void filtersNarrow() {
        assertThat(items(as("ta-a").getForEntity(
                url("/admin/observe/requests?org=" + orgA + "&model=gpt-4o"), Map.class).getBody()))
                .hasSize(1);
        assertThat(items(as("ta-a").getForEntity(
                url("/admin/observe/requests?org=" + orgA + "&cache_hit=true"), Map.class).getBody()))
                .hasSize(1);
        // a model that exists ONLY in the other org yields nothing (not a leak)
        assertThat(items(as("ta-a").getForEntity(
                url("/admin/observe/requests?org=" + orgA + "&model=claude-sonnet"), Map.class).getBody()))
                .isEmpty();
    }

    @Test
    @DisplayName("pagination — size clamps to the cap, pages walk without overlap")
    void paginationBounds() {
        Map<String, Object> huge = as("ta-a").getForEntity(
                url("/admin/observe/requests?org=" + orgA + "&size=99999"), Map.class).getBody();
        assertThat(huge.get("size")).isEqualTo(ObserveController.MAX_PAGE_SIZE);

        Map<String, Object> p0 = as("ta-a").getForEntity(
                url("/admin/observe/requests?org=" + orgA + "&size=1&page=0"), Map.class).getBody();
        Map<String, Object> p1 = as("ta-a").getForEntity(
                url("/admin/observe/requests?org=" + orgA + "&size=1&page=1"), Map.class).getBody();
        assertThat(items(p0)).hasSize(1);
        assertThat(items(p1)).hasSize(1);
        assertThat(items(p0).get(0).get("id")).isNotEqualTo(items(p1).get(0).get("id"));
        assertThat(((Number) p0.get("total_items")).longValue()).isEqualTo(2);
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private TestRestTemplate as(String user) {
        return rest.withBasicAuth(user, "Fixture-pw-password");
    }

    private UUID orgId(String name) {
        return UUID.fromString((String) as("admin").postForEntity(
                url("/admin/organizations"), Map.of("name", name), Map.class).getBody().get("id"));
    }

    private void mintTenantAdmin(String username, UUID org) {
        as("admin").postForEntity(url("/admin/users"),
                Map.of("username", username, "password", "Fixture-pw-password",
                        "role", "TENANT_ADMIN", "org_id", org.toString()), Map.class);
    }

    private long save(UUID org, String model, String provider, int in, int out,
                      BigDecimal cost, boolean cacheHit, String traceId) {
        return usageEvents.save(new UsageEvent(org, null, null, UUID.randomUUID(),
                model, provider, in, out, in + out, cost, cacheHit, traceId)).getId();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> body) {
        return (List<Map<String, Object>>) body.get("items");
    }

    /** Strips the probed id out of the error body so foreign vs missing compare byte-identical. */
    private static String normalize(String body, long id) {
        return body == null ? "" : body.replace(String.valueOf(id), "<id>");
    }

    @Test
    void dispatchHistoryUsesInternalIdentityAndTenantWithBoundedPages() {
        UUID request = UUID.randomUUID();
        jdbc.update("update usage_events set request_id = ? where id = ?", request, rowA1);
        for (int sequence = 1; sequence <= 3; sequence++) {
            dispatches.save(new dev.pointsman.gateway.tenancy.ProviderDispatch(UUID.randomUUID(), request, sequence,
                    0, sequence, sequence == 3 ? orgB : orgA, null, null, null, "openai", "model-" + sequence,
                    UUID.randomUUID(), false, java.time.Instant.now(), null,
                    dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.UNKNOWN, null, null, null, null, null, "UNKNOWN"));
        }
        var first = as("ta-a").getForEntity(url("/admin/observe/requests/" + rowA1 + "/dispatches?size=1"), Map.class);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getBody().get("request_id")).isEqualTo(request.toString());
        assertThat(first.getBody().get("correlation_available")).isEqualTo(true);
        // the test profile runs without the durable journal: recording is reported OFF, rows saved directly still show
        assertThat(first.getBody().get("recording_enabled")).isEqualTo(false);
        assertThat(first.getBody().get("has_next")).isEqualTo(true);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) first.getBody().get("items");
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().get("model")).isEqualTo("model-1");
        assertThat(rows.getFirst().get("cost_usd")).isNull();
        assertThat(rows.getFirst()).doesNotContainKey("provider_credential_id");
        var second = as("ta-a").getForEntity(url("/admin/observe/requests/" + rowA1 + "/dispatches?size=1&page=1"), Map.class);
        assertThat(second.getBody().get("has_next")).isEqualTo(false);
        assertThat(((List<Map<String,Object>>)second.getBody().get("items")).getFirst().get("model")).isEqualTo("model-2");
    }

    @Test
    void dispatchHistoryKeepsForeignAndMissingIdsIndistinguishableAndLegacyExplicit() {
        var foreign = as("ta-a").getForEntity(url("/admin/observe/requests/" + rowB1 + "/dispatches"), String.class);
        var missing = as("ta-a").getForEntity(url("/admin/observe/requests/999999999/dispatches"), String.class);
        assertThat(foreign.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(normalize(foreign.getBody(), rowB1)).isEqualTo(normalize(missing.getBody(), 999999999L));
        var legacy = as("ta-a").getForEntity(url("/admin/observe/requests/" + rowA2 + "/dispatches"), Map.class);
        assertThat(legacy.getBody().get("correlation_available")).isEqualTo(false);
        assertThat(legacy.getBody().get("recording_enabled")).isEqualTo(false);
        assertThat((List<?>)legacy.getBody().get("items")).isEmpty();
    }
}
