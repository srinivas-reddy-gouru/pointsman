package io.illg.gateway.api.admin;

import io.illg.gateway.tenancy.AdminAccount;
import io.illg.gateway.tenancy.AdminAccountRepository;
import io.illg.gateway.tenancy.Role;
import io.illg.gateway.tenancy.TenantRepository;
import io.illg.gateway.tenancy.VirtualKeyRepository;
import org.junit.jupiter.api.BeforeEach;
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
 * End-to-end test of the {@code /admin/**} control-plane API: HTTP Basic authorisation plus the
 * full provisioning lifecycle (create tenant → issue key → list → revoke; create/list users), run
 * against the booted app with an in-memory H2 database (the {@code test} profile).
 *
 * <p>Also covers the Step&nbsp;7 role + method-security behaviour: TENANT_ADMIN can operate on
 * their own tenant's keys but not on other tenants', and VIEWER is restricted to reads.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class AdminApiIntegrationTest {

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    AdminAccountRepository users;
    @Autowired
    TenantRepository tenants;
    @Autowired
    VirtualKeyRepository keys;
    @Autowired
    PasswordEncoder passwordEncoder;

    @BeforeEach
    void seedAdmin() {
        // Isolate each test: no leftover rows, exactly one known admin to authenticate as.
        keys.deleteAll();
        tenants.deleteAll();
        users.deleteAll();
        users.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private TestRestTemplate asAdmin() {
        return rest.withBasicAuth("admin", "pw");
    }

    @Test
    void rejectsUnauthenticatedAccess() {
        assertThat(rest.getForEntity(url("/admin/tenants"), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void rejectsDisabledAdmin() {
        AdminAccount ghost = new AdminAccount("ghost", passwordEncoder.encode("pw2"), Role.ADMIN);
        ghost.setEnabled(false);
        users.save(ghost);
        assertThat(rest.withBasicAuth("ghost", "pw2").getForEntity(url("/admin/tenants"), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @SuppressWarnings("unchecked")
    void fullProvisioningLifecycle() {
        TestRestTemplate admin = asAdmin();

        // 1. Create a tenant.
        var tenantResp = admin.postForEntity(url("/admin/tenants"), Map.of("name", "Acme Corp"), Map.class);
        assertThat(tenantResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String tenantId = (String) tenantResp.getBody().get("id");
        assertThat(tenantId).isNotBlank();

        // 2. Issue a scoped key — the raw secret is returned exactly once.
        var keyResp = admin.postForEntity(url("/admin/tenants/" + tenantId + "/keys"),
                Map.of("label", "prod-backend", "allowed_models", List.of("gpt-4o-mini")), Map.class);
        assertThat(keyResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> issued = keyResp.getBody();
        assertThat((String) issued.get("key")).startsWith("sk-illg-");
        assertThat((String) issued.get("key_prefix")).hasSize(8);
        assertThat((List<String>) issued.get("allowed_models")).containsExactly("gpt-4o-mini");
        String keyId = (String) issued.get("id");

        // 3. List keys — the raw secret is NEVER present in a listing, only the display prefix.
        var listResp = admin.getForEntity(url("/admin/tenants/" + tenantId + "/keys"), List.class);
        assertThat(listResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> listed = listResp.getBody();
        assertThat(listed).hasSize(1);
        assertThat(listed.get(0)).containsKey("key_prefix").doesNotContainKey("key");
        assertThat(listed.get(0).get("revoked")).isEqualTo(false);

        // 4. Revoke the key — 204, and it now reads back as revoked.
        var deleteResp = admin.exchange(url("/admin/keys/" + keyId),
                org.springframework.http.HttpMethod.DELETE, null, Void.class);
        assertThat(deleteResp.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        List<Map<String, Object>> afterRevoke =
                admin.getForEntity(url("/admin/tenants/" + tenantId + "/keys"), List.class).getBody();
        assertThat(afterRevoke.get(0).get("revoked")).isEqualTo(true);

        // 5. Create a second admin account — the listing never exposes a password hash.
        var userResp = admin.postForEntity(url("/admin/users"),
                Map.of("username", "alice", "password", "alice-pw"), Map.class);
        assertThat(userResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(userResp.getBody().get("role")).isEqualTo("ADMIN");
        assertThat(userResp.getBody().get("tenant_id")).isNull();   // global ADMIN

        List<Map<String, Object>> allUsers = admin.getForEntity(url("/admin/users"), List.class).getBody();
        assertThat(allUsers).extracting(u -> u.get("username")).contains("admin", "alice");
        assertThat(allUsers).allSatisfy(u -> assertThat(u).doesNotContainKey("password_hash"));
    }

    @Test
    void issuingKeyForUnknownTenantReturns404() {
        var resp = asAdmin().postForEntity(
                url("/admin/tenants/" + UUID.randomUUID() + "/keys"), Map.of(), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void duplicateUsernameReturns409() {
        var resp = asAdmin().postForEntity(url("/admin/users"),
                Map.of("username", "admin", "password", "whatever"), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    @SuppressWarnings("unchecked")
    void tenantAdminCanIssueAndListKeysForOwnTenant() {
        // ADMIN creates a tenant and a TENANT_ADMIN for it.
        var tenantResp = asAdmin().postForEntity(url("/admin/tenants"),
                Map.of("name", "Widget Co"), Map.class);
        String tenantId = (String) tenantResp.getBody().get("id");

        asAdmin().postForEntity(url("/admin/users"),
                Map.of("username", "ta-alice", "password", "ta-pw",
                        "role", "TENANT_ADMIN", "tenant_id", tenantId),
                Map.class);

        TestRestTemplate taAlice = rest.withBasicAuth("ta-alice", "ta-pw");

        // TENANT_ADMIN can issue a key for their own tenant.
        var keyResp = taAlice.postForEntity(url("/admin/tenants/" + tenantId + "/keys"),
                Map.of("label", "my-key"), Map.class);
        assertThat(keyResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        // TENANT_ADMIN can list keys for their own tenant.
        var listResp = taAlice.getForEntity(url("/admin/tenants/" + tenantId + "/keys"), List.class);
        assertThat(listResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(listResp.getBody()).hasSize(1);
    }

    @Test
    void tenantAdminCannotIssueKeysForAnotherTenant() {
        // Create two tenants.
        var t1Resp = asAdmin().postForEntity(url("/admin/tenants"), Map.of("name", "Tenant 1"), Map.class);
        String t1Id = (String) t1Resp.getBody().get("id");
        var t2Resp = asAdmin().postForEntity(url("/admin/tenants"), Map.of("name", "Tenant 2"), Map.class);
        String t2Id = (String) t2Resp.getBody().get("id");

        // TENANT_ADMIN scoped to Tenant 1.
        asAdmin().postForEntity(url("/admin/users"),
                Map.of("username", "ta-t1", "password", "pw",
                        "role", "TENANT_ADMIN", "tenant_id", t1Id),
                Map.class);

        TestRestTemplate ta = rest.withBasicAuth("ta-t1", "pw");

        // Attempting to issue a key on Tenant 2 must be forbidden (403).
        var resp = ta.postForEntity(url("/admin/tenants/" + t2Id + "/keys"), Map.of(), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void viewerCanListKeysForOwnTenantButNotCreateThem() {
        var tenantResp = asAdmin().postForEntity(url("/admin/tenants"),
                Map.of("name", "View Only Co"), Map.class);
        String tenantId = (String) tenantResp.getBody().get("id");

        // Seed one key so the list is non-empty.
        asAdmin().postForEntity(url("/admin/tenants/" + tenantId + "/keys"),
                Map.of("label", "existing"), Map.class);

        asAdmin().postForEntity(url("/admin/users"),
                Map.of("username", "viewer-bob", "password", "bob-pw",
                        "role", "VIEWER", "tenant_id", tenantId),
                Map.class);

        TestRestTemplate bob = rest.withBasicAuth("viewer-bob", "bob-pw");

        // VIEWER can list keys for their tenant.
        var listResp = bob.getForEntity(url("/admin/tenants/" + tenantId + "/keys"), List.class);
        assertThat(listResp.getStatusCode()).isEqualTo(HttpStatus.OK);

        // VIEWER cannot issue keys.
        var issueResp = bob.postForEntity(url("/admin/tenants/" + tenantId + "/keys"), Map.of(), Map.class);
        assertThat(issueResp.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }
}
