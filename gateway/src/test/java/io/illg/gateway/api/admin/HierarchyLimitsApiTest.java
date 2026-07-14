package io.illg.gateway.api.admin;

import io.illg.gateway.tenancy.AdminAccount;
import io.illg.gateway.tenancy.AdminAccountRepository;
import io.illg.gateway.tenancy.Role;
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
 * Slice 2a — the restrict-only limit clamp + per-node effective read. Pins:
 * <ul>
 *   <li><b>M-CLAMP-CHILD-LE-PARENT</b>: a node's positive limit may not be SET above its parent effective
 *       ceiling — the update AND the create paths reject with 400. Mutation: drop the clamp call → the
 *       write succeeds (200) → red.</li>
 *   <li><b>M-CLAMP-EFFECTIVE-NOT-SET</b>: the ceiling is the parent's <b>effective</b> value (chain-walked),
 *       not its raw immediate-parent set value — org=$100, app=inherit, user=$500 is rejected and names the
 *       ORG. Mutation: resolve only the immediate parent's set value (the inheriting app has no cap) → the
 *       user write succeeds → red.</li>
 *   <li><b>M-CROSS-ORG-ISOLATION</b>: a TENANT_ADMIN cannot PUT limits on a foreign org's app / user / key
 *       (404-as-missing). Mutation: drop a gate → the cross-org write succeeds → red.</li>
 * </ul>
 * The effective read reports set / ceiling / effective (min-wins) with the binding ancestor.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "illg.test.context-fork=hierarchy-limits")
@ActiveProfiles("test")
class HierarchyLimitsApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired PasswordEncoder passwordEncoder;

    private UUID orgA, orgB, appA, appB, userA, userB, keyB;

    @BeforeEach
    void seed() {
        accounts.deleteAll();
        accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
        orgA = createOrg("Alpha"); orgB = createOrg("Beta");
        accounts.save(new AdminAccount("tenantA", passwordEncoder.encode("pw"), Role.TENANT_ADMIN, orgA));
        appA = createApp(orgA, "A-app"); appB = createApp(orgB, "B-app");
        userA = createUser(appA, "a@alpha.dev"); userB = createUser(appB, "b@beta.dev");
        keyB = issueKeyUnderUser(userB);
        // The operator sets orgA's budget ceiling to $100 (ADMIN-only, the tenant's envelope).
        assertThat(putLimits("admin", "/admin/organizations/" + orgA + "/limits", Map.of("max_budget", 100)))
                .isEqualTo(HttpStatus.OK);
    }

    // ── M-CLAMP-CHILD-LE-PARENT ────────────────────────────────────────────────────

    @Test
    @DisplayName("M-CLAMP-CHILD-LE-PARENT: a child limit above the parent ceiling is a 400 on update AND create")
    void childAboveParentIsRejected() {
        // update: user budget $500 > org $100 → 400; $50 (within) → 200
        assertThat(putLimits("admin", "/admin/users/" + userA + "/limits", Map.of("max_budget", 500)))
                .as("user above org ceiling").isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(putLimits("admin", "/admin/users/" + userA + "/limits", Map.of("max_budget", 50)))
                .as("user within ceiling").isEqualTo(HttpStatus.OK);
        // create path: a new app with budget $500 under org $100 → 400 (the create paths clamp too)
        assertThat(rest.withBasicAuth("admin", "pw").postForEntity(
                        url("/admin/organizations/" + orgA + "/apps"), Map.of("name", "big", "max_budget", 500), Map.class)
                .getStatusCode()).as("create app above org ceiling").isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ── M-CLAMP-EFFECTIVE-NOT-SET ───────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("M-CLAMP-EFFECTIVE-NOT-SET: the ceiling is the chain-walked effective value, not the immediate parent's set value")
    void ceilingIsTheEffectiveParentNotTheRawSet() {
        // appA sets NO budget (inherit). A user under it proposing $500 must still be rejected — the walk
        // passes the inheriting app and binds on the org's $100. And the error must name the ORG.
        var resp = rest.withBasicAuth("admin", "pw").exchange(
                url("/admin/users/" + userA + "/limits"),
                org.springframework.http.HttpMethod.PUT,
                new org.springframework.http.HttpEntity<>(Map.of("max_budget", 500)), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        Map<String, Object> error = (Map<String, Object>) resp.getBody().get("error");
        assertThat((String) error.get("message")).as("names the binding ancestor").contains("org").contains("$100");
    }

    // ── M-CROSS-ORG-ISOLATION (per endpoint) ─────────────────────────────────────────

    @Test
    @DisplayName("M-CROSS-ORG-ISOLATION: a TENANT_ADMIN cannot set limits on a foreign org's app / user / key")
    void tenantCannotWriteForeignLimits() {
        // own app — allowed (within org ceiling, empty body)
        assertThat(putLimits("tenantA", "/admin/apps/" + appA + "/limits", Map.of())).isEqualTo(HttpStatus.OK);
        // foreign app / user / key — 404-as-missing
        assertThat(putLimits("tenantA", "/admin/apps/" + appB + "/limits", Map.of("max_budget", 10)))
                .as("foreign app").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(putLimits("tenantA", "/admin/users/" + userB + "/limits", Map.of("max_budget", 10)))
                .as("foreign user").isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(putLimits("tenantA", "/admin/keys/" + keyB + "/limits", Map.of("max_budget", 10)))
                .as("foreign key").isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ── the effective read ───────────────────────────────────────────────────────────

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("the effective read reports set / ceiling / effective (min-wins) with the binding ancestor")
    void effectiveReadResolvesTheChain() {
        // userA sets no budget yet → inherits the org's $100 ceiling as its effective
        Map<String, Object> before = get("admin", "/admin/users/" + userA + "/effective-limits");
        Map<String, Object> b0 = (Map<String, Object>) before.get("budget_usd");
        assertThat(b0.get("set")).as("no own cap").isNull();
        assertThat(((Number) b0.get("ceiling")).intValue()).isEqualTo(100);
        assertThat(((Number) b0.get("effective")).intValue()).as("inherits the org ceiling").isEqualTo(100);
        assertThat(b0.get("ceiling_source")).isEqualTo("org");

        // set userA budget $50 (< $100) → set=50, effective=50 (its own, tighter), ceiling still 100
        assertThat(putLimits("admin", "/admin/users/" + userA + "/limits", Map.of("max_budget", 50))).isEqualTo(HttpStatus.OK);
        Map<String, Object> b1 = (Map<String, Object>) get("admin", "/admin/users/" + userA + "/effective-limits").get("budget_usd");
        assertThat(((Number) b1.get("set")).intValue()).isEqualTo(50);
        assertThat(((Number) b1.get("effective")).intValue()).isEqualTo(50);
        assertThat(((Number) b1.get("ceiling")).intValue()).isEqualTo(100);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────

    private HttpStatus putLimits(String user, String path, Map<String, Object> body) {
        return (HttpStatus) rest.withBasicAuth(user, "pw").exchange(url(path),
                org.springframework.http.HttpMethod.PUT,
                new org.springframework.http.HttpEntity<>(body), Map.class).getStatusCode();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> get(String user, String path) {
        return rest.withBasicAuth(user, "pw").getForEntity(url(path), Map.class).getBody();
    }

    private UUID issueKeyUnderUser(UUID userId) {
        return UUID.fromString((String) rest.withBasicAuth("admin", "pw")
                .postForEntity(url("/admin/users/" + userId + "/keys"), Map.of("label", "k"), Map.class).getBody().get("id"));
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

    private String url(String p) {
        return "http://localhost:" + port + p;
    }
}
