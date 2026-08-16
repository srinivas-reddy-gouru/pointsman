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
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Slice 1a — the scale-ready hierarchy drill's list endpoints. The load-bearing pins:
 *
 * <ul>
 *   <li><b>M-CROSS-ORG-ISOLATION</b> (the security pin): the org-scope SpEL gate is the single
 *       chokepoint between a scoped admin and another tenant's entities. A TENANT_ADMIN listing or
 *       getting ANOTHER org's apps/keys/org gets 403 — never data. Mutation: drop the gate on any
 *       of these endpoints → the cross-org list 200s with data → red.</li>
 *   <li><b>M-PAGE-BOUNDED</b>: no list returns unbounded — {@code size} is clamped to
 *       {@link AdminPaging#MAX_PAGE_SIZE}. Mutation: uncap size → the clamp assertion reddens.</li>
 *   <li>the shape + counts: every list is the shared page envelope; the roster carries batched
 *       apps/keys counts (never a per-row query).</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=hierarchy-list")
@ActiveProfiles("test")
class HierarchyListApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository users;
    @Autowired PasswordEncoder passwordEncoder;

    private UUID orgA;
    private UUID orgB;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void seed() {
        users.deleteAll();
        users.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));

        orgA = createOrg("Alpha Org");
        orgB = createOrg("Beta Org");
        // a TENANT_ADMIN scoped to org A (its principal.orgId must gate every cross-org read)
        users.save(new AdminAccount("tenantA", passwordEncoder.encode("pw"), Role.TENANT_ADMIN, orgA));

        // give each org a couple of apps + keys so the lists are non-empty
        for (int i = 0; i < 3; i++) createApp(orgA, "A-app-" + i);
        for (int i = 0; i < 2; i++) createApp(orgB, "B-app-" + i);
        createKey(orgA); createKey(orgA); createKey(orgB);
    }

    // ── M-CROSS-ORG-ISOLATION ────────────────────────────────────────────────────

    @Test
    @DisplayName("M-CROSS-ORG-ISOLATION: a TENANT_ADMIN reads ONLY their own org — cross-org apps/keys/org are 403")
    void tenantCannotReadForeignOrg() {
        // own org — allowed
        assertThat(get("tenantA", "/admin/organizations/" + orgA + "/apps").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get("tenantA", "/admin/organizations/" + orgA + "/keys").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get("tenantA", "/admin/organizations/" + orgA).getStatusCode()).isEqualTo(HttpStatus.OK);

        // another tenant's org — 403, never data
        assertThat(get("tenantA", "/admin/organizations/" + orgB + "/apps").getStatusCode())
                .as("cross-org apps").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get("tenantA", "/admin/organizations/" + orgB + "/keys").getStatusCode())
                .as("cross-org keys").isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get("tenantA", "/admin/organizations/" + orgB).getStatusCode())
                .as("cross-org org get").isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("the roster is ADMIN-only: a TENANT_ADMIN gets 403 (it spans all tenants)")
    void rosterIsAdminOnly() {
        assertThat(get("tenantA", "/admin/organizations").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get("admin", "/admin/organizations").getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // ── M-PAGE-BOUNDED ────────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("M-PAGE-BOUNDED: an over-max size is clamped to 100 — no unbounded scan")
    void sizeIsClamped() {
        Map<String, Object> body = get("admin", "/admin/organizations?size=500", Map.class).getBody();
        assertThat(((Number) body.get("size")).intValue())
                .as("size clamped to MAX_PAGE_SIZE").isEqualTo(AdminPaging.MAX_PAGE_SIZE);
    }

    // ── shape + batched counts ────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("the roster is the shared page envelope and carries batched apps/keys counts")
    void rosterShapeAndCounts() {
        Map<String, Object> body = get("admin", "/admin/organizations?size=100", Map.class).getBody();
        assertThat(body).containsKeys("items", "page", "size", "total_items", "total_pages");
        List<Map<String, Object>> items = (List<Map<String, Object>>) body.get("items");
        Map<String, Object> a = items.stream().filter(o -> orgA.toString().equals(o.get("id"))).findFirst().orElseThrow();
        assertThat(((Number) a.get("apps_count")).intValue()).as("batched apps count").isEqualTo(3);
        assertThat(((Number) a.get("keys_count")).intValue()).as("batched keys count").isEqualTo(2);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("apps list is paginated + name-searchable within the org")
    void appsSearchAndPage() {
        Map<String, Object> all = get("admin", "/admin/organizations/" + orgA + "/apps", Map.class).getBody();
        assertThat(((Number) all.get("total_items")).intValue()).isEqualTo(3);
        Map<String, Object> hit = get("admin", "/admin/organizations/" + orgA + "/apps?search=A-app-1", Map.class).getBody();
        assertThat(((Number) hit.get("total_items")).intValue()).as("server-side search narrows").isEqualTo(1);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────

    private UUID createOrg(String name) {
        Map<?, ?> body = rest.withBasicAuth("admin", "pw")
                .postForEntity(url("/admin/organizations"), Map.of("name", name), Map.class).getBody();
        return UUID.fromString((String) body.get("id"));
    }

    private void createApp(UUID orgId, String name) {
        rest.withBasicAuth("admin", "pw")
                .postForEntity(url("/admin/organizations/" + orgId + "/apps"), Map.of("name", name), Map.class);
    }

    private void createKey(UUID orgId) {
        rest.withBasicAuth("admin", "pw")
                .postForEntity(url("/admin/organizations/" + orgId + "/keys"), Map.of("kind", "service"), Map.class);
    }

    private org.springframework.http.ResponseEntity<String> get(String user, String path) {
        return rest.withBasicAuth(user, "pw").getForEntity(url(path), String.class);
    }

    @SuppressWarnings("rawtypes")
    private org.springframework.http.ResponseEntity<Map> get(String user, String path, Class<Map> t) {
        return rest.withBasicAuth(user, "pw").getForEntity(url(path), t);
    }

    private String url(String p) {
        return "http://localhost:" + port + p;
    }
}
