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

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Slice 1b — the Users tier endpoints. The pins:
 * <ul>
 *   <li><b>M-CROSS-ORG-ISOLATION</b>: every user/keys endpoint is scoped. A TENANT_ADMIN reading
 *       another org's users (403), a foreign app's users (404-as-missing), or a foreign user's keys
 *       (404) gets no data. Mutation: drop a gate → cross-org read succeeds → red.</li>
 *   <li><b>M-USER-ATTRIBUTED</b>: a key created under a user is attributed to it (user_id set) and
 *       inherits the user's app/org chain — so it appears in that user's keys list. Mutation: issue
 *       without the userId (standalone) → the user's keys list is empty → red.</li>
 *   <li><b>M-STANDALONE-ONLY</b>: the app's "standalone keys" view shows only user-less keys — an
 *       attributed key has ONE home (under its user), never a second one under the app. Mutation:
 *       drop the {@code user_id IS NULL} filter → the standalone view shows attributed keys → red.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=hierarchy-users")
@ActiveProfiles("test")
class HierarchyUserApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired dev.pointsman.gateway.identity.UserRepository users;
    @Autowired PasswordEncoder passwordEncoder;

    private UUID orgA, orgB, appA, appB, userA, userB;

    @BeforeEach
    void seed() {
        accounts.deleteAll();
        accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
        orgA = createOrg("Alpha"); orgB = createOrg("Beta");
        accounts.save(new AdminAccount("tenantA", passwordEncoder.encode("pw"), Role.TENANT_ADMIN, orgA));
        appA = createApp(orgA, "A-app"); appB = createApp(orgB, "B-app");
        userA = createUser(appA, "a@alpha.dev"); userB = createUser(appB, "b@beta.dev");
    }

    // ── M-CROSS-ORG-ISOLATION ────────────────────────────────────────────────────

    @Test
    @DisplayName("M-CROSS-ORG-ISOLATION: a TENANT_ADMIN reads only their own org's users/keys")
    void tenantCannotReadForeignUsers() {
        // own org — allowed
        assertThat(get("tenantA", "/admin/organizations/" + orgA + "/users").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get("tenantA", "/admin/apps/" + appA + "/users").getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get("tenantA", "/admin/users/" + userA + "/keys").getStatusCode()).isEqualTo(HttpStatus.OK);

        // foreign org — 403 (org SpEL)
        assertThat(get("tenantA", "/admin/organizations/" + orgB + "/users").getStatusCode())
                .as("cross-org users list").isEqualTo(HttpStatus.FORBIDDEN);
        // foreign app / user — 404-as-missing (id-probe: can't even confirm existence)
        assertThat(get("tenantA", "/admin/apps/" + appB + "/users").getStatusCode())
                .as("foreign app users").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get("tenantA", "/admin/users/" + userB + "/keys").getStatusCode())
                .as("foreign user keys").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(get("tenantA", "/admin/users/" + userB).getStatusCode())
                .as("foreign user get").isEqualTo(HttpStatus.NOT_FOUND);
    }

    /** CORE-4 group three: found MISSING by the org-direct visibility mutation surviving the
     *  whole net - the existing foreign-user pin covers app-scoped users (WorkspaceScope path)
     *  only. An org-direct user (no app) is scoped by its org alone, and a foreign one must be
     *  the same 404 as a missing one. */
    @Test
    @DisplayName("M-CROSS-ORG-ISOLATION: an ORG-DIRECT user (no app) is org-scoped - foreign = 404-as-missing")
    void tenantCannotReadForeignOrgDirectUser() {
        UUID foreignDirect = users.save(new dev.pointsman.gateway.identity.User("direct-b@beta.dev", orgB, null)).getId();
        UUID ownDirect = users.save(new dev.pointsman.gateway.identity.User("direct-a@alpha.dev", orgA, null)).getId();
        assertThat(get("tenantA", "/admin/users/" + ownDirect).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(get("tenantA", "/admin/users/" + foreignDirect).getStatusCode())
                .as("foreign org-direct user is 404-as-missing").isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ── M-USER-ATTRIBUTED ─────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("M-USER-ATTRIBUTED: a key created under a user is attributed to it (appears in the user's keys)")
    void keyIsAttributedToTheUser() {
        // no keys yet for either user
        assertThat(userKeyCount(userA)).isZero();

        var issued = rest.withBasicAuth("admin", "pw")
                .postForEntity(url("/admin/users/" + userA + "/keys"), Map.of("label", "attributed", "kind", "service"), Map.class);
        assertThat(issued.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        // the key now appears under userA (user_id set), and NOT under userB
        assertThat(userKeyCount(userA)).as("attributed to userA").isEqualTo(1);
        assertThat(userKeyCount(userB)).as("not attributed to userB").isZero();
        // it inherited the app chain (app_id derived from the user) — the app's TOTAL key count sees it …
        assertThat(appKeyCount(orgA, appA)).as("inherited app chain (app_id from user)").isEqualTo(1);
        // … but it has ONE home: the app's STANDALONE view excludes it (it has a user).
        assertThat(((Number) get("admin", "/admin/apps/" + appA + "/keys", Map.class).getBody().get("total_items")).intValue())
                .as("attributed key is not in the app's standalone view").isZero();
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("M-STANDALONE-ONLY: the app's standalone view shows only user-less keys (attributed keys have one home)")
    void standaloneViewShowsOnlyUserlessKeys() {
        // one standalone (service) key directly under the app …
        rest.withBasicAuth("admin", "pw").postForEntity(url("/admin/apps/" + appA + "/keys"), Map.of("label", "service", "kind", "service"), Map.class);
        // … and one attributed key under a user in the SAME app
        rest.withBasicAuth("admin", "pw").postForEntity(url("/admin/users/" + userA + "/keys"), Map.of("label", "attributed", "kind", "service"), Map.class);

        // the standalone view shows ONLY the user-less one (mutation: drop the user_id-null filter → 2 → red)
        Map<String, Object> body = get("admin", "/admin/apps/" + appA + "/keys", Map.class).getBody();
        assertThat(((Number) body.get("total_items")).intValue()).as("standalone excludes attributed").isEqualTo(1);
        var items = (java.util.List<Map<String, Object>>) body.get("items");
        assertThat(items.get(0).get("label")).isEqualTo("service");
        // the attributed key has its home under its user, not here
        assertThat(userKeyCount(userA)).as("attributed key lives under its user").isEqualTo(1);
        // and the app's TOTAL key count sees both (standalone + attributed) — column is a total, view is a subset
        assertThat(appKeyCount(orgA, appA)).as("app total = standalone + attributed").isEqualTo(2);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("the users list is the shared page envelope with a batched keys_count")
    void usersPageShape() {
        rest.withBasicAuth("admin", "pw").postForEntity(url("/admin/users/" + userA + "/keys"), Map.of("kind", "service"), Map.class);
        Map<String, Object> body = get("admin", "/admin/apps/" + appA + "/users", Map.class).getBody();
        assertThat(body).containsKeys("items", "page", "size", "total_items", "total_pages");
        var items = (java.util.List<Map<String, Object>>) body.get("items");
        Map<String, Object> u = items.stream().filter(x -> userA.toString().equals(x.get("id"))).findFirst().orElseThrow();
        assertThat(u.get("email")).isEqualTo("a@alpha.dev");
        assertThat(((Number) u.get("keys_count")).intValue()).as("batched keys count").isEqualTo(1);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private int userKeyCount(UUID userId) {
        return ((Number) get("admin", "/admin/users/" + userId + "/keys", Map.class).getBody().get("total_items")).intValue();
    }

    /** The app's TOTAL key count (attributed + standalone) from the apps-list batched grouped count. */
    @SuppressWarnings("unchecked")
    private int appKeyCount(UUID orgId, UUID appId) {
        var items = (java.util.List<Map<String, Object>>) get("admin", "/admin/organizations/" + orgId + "/apps", Map.class).getBody().get("items");
        return items.stream().filter(a -> appId.toString().equals(a.get("id"))).findFirst()
                .map(a -> ((Number) a.get("keys_count")).intValue()).orElseThrow();
    }

    private UUID createOrg(String name) {
        return UUID.fromString((String) rest.withBasicAuth("admin", "pw")
                .postForEntity(url("/admin/organizations"), Map.of("name", name), Map.class).getBody().get("id"));
    }

    private UUID createApp(UUID orgId, String name) {
        return UUID.fromString((String) rest.withBasicAuth("admin", "pw")
                .postForEntity(url("/admin/organizations/" + orgId + "/apps"), Map.of("name", name), Map.class).getBody().get("id"));
    }

    private UUID createUser(UUID appId, String email) {
        return UUID.fromString((String) rest.withBasicAuth("admin", "pw")
                .postForEntity(url("/admin/apps/" + appId + "/users"), Map.of("email", email), Map.class).getBody().get("id"));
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
