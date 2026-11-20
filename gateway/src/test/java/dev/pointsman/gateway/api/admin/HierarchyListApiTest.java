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
        properties = {"pointsman.test.context-fork=hierarchy-list", "pointsman.quality.enabled=true"})
@ActiveProfiles("test")
class HierarchyListApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository users;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired dev.pointsman.gateway.identity.OrganizationRepository organizations;
    @Autowired dev.pointsman.gateway.identity.ApiKeyRepository apiKeys;
    @Autowired dev.pointsman.gateway.quality.policy.QualityPolicySnapshot qualitySnapshot;
    @Autowired dev.pointsman.gateway.quality.policy.QualityPolicyVersionRepository versions;
    @Autowired dev.pointsman.gateway.quality.adjudication.QualityEpochRepository epochs;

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

    @Test
    @SuppressWarnings("unchecked")
    void memberPagesAndExactIdentityLookupsKeepAuthorizationAndWholeCounts() {
        Map apps = get("admin", "/admin/organizations/" + orgA + "/apps", Map.class).getBody();
        String app = ((List<Map>) apps.get("items")).getFirst().get("id").toString();
        assertThat(get("tenantA", "/admin/apps/" + app + "/members/page").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get("tenantA", "/admin/apps/" + app + "/members/page?size=101").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        Map foreign = get("admin", "/admin/organizations/" + orgB + "/apps", Map.class).getBody();
        String foreignApp = ((List<Map>) foreign.get("items")).getFirst().get("id").toString();
        assertThat(get("tenantA", "/admin/apps/" + foreignApp + "/members/page").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        for (String endpoint : List.of("accounts", "organizations")) {
            assertThat(rest.withBasicAuth("tenantA", "pw").postForEntity(url("/admin/lookup/" + endpoint), List.of("admin"), String.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        }
        var accounts = rest.withBasicAuth("admin", "pw").postForEntity(url("/admin/lookup/accounts"), List.of("admin", "absent"), List.class);
        assertThat(accounts.getBody()).hasSize(1);
        assertThat(accounts.getBody().toString()).doesNotContain("password");
        var organizations = rest.withBasicAuth("admin", "pw").postForEntity(url("/admin/lookup/organizations"), List.of("alpha org"), List.class);
        assertThat(organizations.getBody()).allSatisfy(row -> assertThat(((Map) row).get("name")).isEqualTo("Alpha Org"));
        assertThat(organizations.getBody()).anySatisfy(row -> assertThat(((Map) row).get("id").toString()).isEqualTo(orgA.toString()));
    }

    @Test
    void consoleCatalogUsesCompleteScopeAndDoesNotExposeForeignKeysOrTrust() {
        var org=organizations.findById(orgA).orElseThrow();
        org.setAllowPolicy(dev.pointsman.gateway.identity.AllowPolicyKind.EXPLICIT);
        org.setAllowedModels(List.of("gpt-4o-mini"));organizations.save(org);
        var key=apiKeys.findByOrgId(orgA).getFirst();
        var page=get("tenantA","/admin/catalog/page?orgId="+orgA,Map.class);
        assertThat(page.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(page.getBody().get("total")).isEqualTo(2); // model plus its authorized deprecated alias
        assertThat(page.getBody().toString()).contains("gpt-4o-mini").doesNotContain("claude-haiku");
        assertThat(get("tenantA","/admin/catalog/entry?keyId="+key.getId()+"&id=gpt-4o",Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        var exact=rest.withBasicAuth("tenantA","pw").postForEntity(url("/admin/catalog/lookup?keyId="+key.getId()),List.of("gpt-4o-mini","gpt-4o"),List.class);
        assertThat(exact.getBody()).hasSize(1);
        var foreign=apiKeys.findByOrgId(orgB).getFirst();
        assertThat(get("tenantA","/admin/catalog/page?keyId="+foreign.getId(),Map.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get("tenantA","/admin/catalog/page",Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get("tenantA","/admin/budget/trust/page",Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        var apps=get("admin","/admin/organizations/"+orgA+"/apps",Map.class).getBody();
        String app=((Map)((List)apps.get("items")).getFirst()).get("id").toString();
        var foreignApps=get("admin","/admin/organizations/"+orgB+"/apps",Map.class).getBody();
        String foreignApp=((Map)((List)foreignApps.get("items")).getFirst()).get("id").toString();
        assertThat(rest.withBasicAuth("tenantA","pw").postForEntity(url("/admin/lookup/workspaces/"+app+"/users"),List.of("absent@example.invalid"),List.class).getBody()).isEmpty();
        assertThat(rest.withBasicAuth("tenantA","pw").postForEntity(url("/admin/lookup/workspaces/"+foreignApp+"/users"),List.of("absent@example.invalid"),String.class).getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @SuppressWarnings("unchecked")
    void qualityProfilesAndModelsPageBeforeProjectionAndRequireMatchingPolicyVersion() {
        var held=(java.util.concurrent.atomic.AtomicReference<dev.pointsman.gateway.quality.policy.QualityPolicySnapshot.Loaded>)org.springframework.test.util.ReflectionTestUtils.getField(qualitySnapshot,"current");
        var previous=held.get();
        try {
            var qualified=new java.util.HashMap<String,dev.pointsman.gateway.quality.policy.QualityPolicySnapshot.QualifiedModel>();
            for(int n=0;n<61;n++) { String model="model-"+String.format("%03d",n);qualified.put(model,new dev.pointsman.gateway.quality.policy.QualityPolicySnapshot.QualifiedModel(model,"1","digest",java.time.Instant.now().plusSeconds(3600),"epoch","pipe","base")); }
            var profiles=new java.util.ArrayList<dev.pointsman.gateway.quality.policy.QualityPolicySnapshot.RuntimeProfile>();
            for(int n=0;n<61;n++)profiles.add(new dev.pointsman.gateway.quality.policy.QualityPolicySnapshot.RuntimeProfile("profile-"+String.format("%03d",n),"group",n==0,"r","1",List.of("model-000"),java.util.Set.of(),false,java.util.Set.of(),"group_default",null,0,Map.copyOf(qualified),"digest","cost",.8));
            held.set(new dev.pointsman.gateway.quality.policy.QualityPolicySnapshot.Loaded(700,java.time.Instant.now().plusSeconds(3600),"digest",Map.of("group",List.copyOf(profiles)),java.time.Instant.now()));
            var summary=get("admin","/admin/quality/status/summary",Map.class).getBody();
            assertThat(summary.get("profile_total")).isEqualTo(61);assertThat(summary).doesNotContainKey("profiles");
            var page=get("admin","/admin/quality/profiles/page?size=25&page=2",Map.class).getBody();
            assertThat((List<?>)page.get("items")).hasSize(11);
            var profile=(Map)((List<?>)page.get("items")).getFirst();
            assertThat(profile.get("qualified")).isEqualTo(List.of());assertThat(profile.get("qualified_total")).isEqualTo(61);
            assertThat(profile.get("selection")).isEqualTo("cost");assertThat(profile.get("feedback_floor")).isEqualTo(.8);
            String path="/admin/quality/profiles/qualified/page?id=profile-060&version=700&size=25&page=2";
            assertThat((List<?>)get("admin",path,Map.class).getBody().get("items")).hasSize(11);
            assertThat(get("admin",path.replace("700","699"),Map.class).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(get("tenantA",path,Map.class).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(get("admin","/admin/quality/profiles/page?search=_",Map.class).getBody().get("total")).isEqualTo(0);
            assertThat(get("admin","/admin/quality/profiles/page?size=101",Map.class).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        } finally { held.set(previous); }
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

    @Test
    @SuppressWarnings("unchecked")
    void keyBrowserPreservesTenantScopeBoundsAndSecrets() {
        String path = "/admin/organizations/" + orgA + "/keys/browse";
        var first = get("tenantA", path + "?size=1", Map.class).getBody();
        var second = get("tenantA", path + "?size=1&page=1", Map.class).getBody();
        assertThat(((Number) first.get("total")).intValue()).isEqualTo(2);
        assertThat(((Number) first.get("unclassified_total")).intValue()).isZero();
        var rows = (List<Map<String, Object>>) first.get("items");
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst()).doesNotContainKeys("key", "key_hash", "keyHash");
        assertThat(((List<Map<String, Object>>) second.get("items")).getFirst().get("id"))
                .isNotEqualTo(rows.getFirst().get("id"));
        assertThat(get("tenantA", "/admin/organizations/" + orgB + "/keys/browse").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get("tenantA", path + "?size=101").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get("tenantA", path + "?page=-1").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat((List<?>) get("tenantA", path + "?unclassified=true", Map.class).getBody().get("items")).isEmpty();
        jdbc.update("update api_keys set kind = 'UNCLASSIFIED' where id = ?", UUID.fromString((String) rows.getFirst().get("id")));
        jdbc.update("update api_keys set kind = 'UNCLASSIFIED' where org_id = ?", orgB);
        var emptySearch = get("tenantA", path + "?search=absent", Map.class).getBody();
        assertThat(((Number) emptySearch.get("unclassified_total")).intValue()).isEqualTo(1);
        var filtered = get("tenantA", path + "?unclassified=true", Map.class).getBody();
        assertThat(((Number) filtered.get("total")).intValue()).isEqualTo(1);
        assertThat((List<?>) filtered.get("items")).hasSize(1);
        assertThat((List<?>) get("tenantA", path + "?search=absent", Map.class).getBody().get("items")).isEmpty();
    }

    @Test
    @SuppressWarnings("unchecked")
    void accountBrowserIsOperatorOnlyAndSearchesBeyondFirstPage() {
        assertThat(get("tenantA", "/admin/users/page").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        var page = get("admin", "/admin/users/page?size=1&page=1", Map.class).getBody();
        assertThat(((Number) page.get("total_items")).intValue()).isEqualTo(2);
        var row = ((List<Map<String, Object>>) page.get("items")).getFirst();
        assertThat(row.get("username")).isEqualTo("tenantA");
        assertThat(row).doesNotContainKeys("password", "password_hash", "passwordHash");
        assertThat((List<?>) get("admin", "/admin/users/page?search=TENANTA", Map.class).getBody().get("items")).hasSize(1);
        assertThat((List<?>) get("admin", "/admin/users/page?search=_", Map.class).getBody().get("items")).isEmpty();
        assertThat((List<?>) get("admin", "/admin/users/page?search=" + row.get("id"), Map.class).getBody().get("items")).hasSize(1);
        assertThat(get("admin", "/admin/users/page?size=0").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(get("admin", "/admin/users/page?page=100001").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    @SuppressWarnings("unchecked")
    void qualityHistoryPagesKeepOldVersionsReachableAndPayloadsOutOfLists() {
        versions.deleteAll();
        for (int i = 1; i <= 210; i++) {
            var v = new dev.pointsman.gateway.quality.policy.QualityPolicyVersion(i, "{\"test\":true}", "hash-" + i,
                    java.time.Instant.now().plusSeconds(3600), "operator", "version-" + i, null);
            v.supersede();
            versions.save(v);
        }
        String path = "/admin/quality/policy/versions";
        assertThat(get("tenantA", path + "/page").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        var page = get("admin", path + "/page?page=8&size=25", Map.class).getBody();
        assertThat(((Number) page.get("total_items")).intValue()).isEqualTo(210);
        var rows = (List<Map<String, Object>>) page.get("items");
        assertThat(rows).hasSize(10);
        assertThat(((Number) rows.getLast().get("version")).intValue()).isEqualTo(1);
        assertThat(rows.getFirst()).doesNotContainKey("document");
        assertThat(get("admin", path + "/1", Map.class).getBody().get("document")).isEqualTo("{\"test\":true}");
        assertThat(get("admin", path + "/9999").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat((List<?>) get("admin", path + "/page?search=version-210", Map.class).getBody().get("items")).hasSize(1);
        assertThat(get("admin", path + "/page?size=101").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    @SuppressWarnings("unchecked")
    void epochPagesPreserveFlagsAndLiteralSearchWithDeterministicTies() {
        epochs.deleteAll();
        for (int i = 0; i < 60; i++) {
            epochs.save(new dev.pointsman.gateway.quality.adjudication.QualityEpoch("support", "{}", "hash-" + i,
                    "corpus", true, true, 1, "operator"));
        }
        jdbc.update("update quality_epochs set registered_at = ?", java.sql.Timestamp.from(java.time.Instant.parse("2026-01-01T00:00:00Z")));
        String path = "/admin/quality/epochs/page";
        assertThat(get("tenantA", path).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        var first = get("admin", path, Map.class).getBody();
        var second = get("admin", path + "?page=1", Map.class).getBody();
        assertThat(((Number) first.get("total_items")).intValue()).isEqualTo(60);
        var rows = (List<Map<String, Object>>) first.get("items");
        assertThat(rows).hasSize(25);
        assertThat(rows.getFirst()).containsEntry("illustrative", true).containsEntry("respecified_after_look", true)
                .doesNotContainKeys("spec", "result");
        assertThat(((List<Map<String, Object>>) second.get("items")).stream().map(r -> r.get("id")).toList())
                .doesNotContainAnyElementsOf(rows.stream().map(r -> r.get("id")).toList());
        assertThat((List<?>) get("admin", path + "?search=_", Map.class).getBody().get("items")).isEmpty();
        assertThat(((Number) get("admin", path + "?search=SUPPORT", Map.class).getBody().get("total_items")).intValue()).isEqualTo(60);
        assertThat(get("admin", path + "?search=" + "x".repeat(201)).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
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
