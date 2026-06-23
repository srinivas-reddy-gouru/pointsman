package io.illg.gateway.api.admin;

import io.illg.gateway.tenancy.AdminUser;
import io.illg.gateway.tenancy.AdminUserRepository;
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

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end test of the {@code /admin/**} control-plane API: HTTP Basic authorisation plus the full
 * provisioning lifecycle (create tenant → issue key → list → revoke; create/list users), run against
 * the booted app with an in-memory H2 database (the {@code test} profile).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class AdminApiIntegrationTest {

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    AdminUserRepository users;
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
        users.save(new AdminUser("admin", passwordEncoder.encode("pw"), Role.ADMIN));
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
        AdminUser ghost = new AdminUser("ghost", passwordEncoder.encode("pw2"), Role.ADMIN);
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

        List<Map<String, Object>> allUsers = admin.getForEntity(url("/admin/users"), List.class).getBody();
        assertThat(allUsers).extracting(u -> u.get("username")).contains("admin", "alice");
        assertThat(allUsers).allSatisfy(u -> assertThat(u).doesNotContainKey("password_hash"));
    }

    @Test
    void issuingKeyForUnknownTenantReturns404() {
        var resp = asAdmin().postForEntity(
                url("/admin/tenants/" + java.util.UUID.randomUUID() + "/keys"), Map.of(), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void duplicateUsernameReturns409() {
        var resp = asAdmin().postForEntity(url("/admin/users"),
                Map.of("username", "admin", "password", "whatever"), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }
}
