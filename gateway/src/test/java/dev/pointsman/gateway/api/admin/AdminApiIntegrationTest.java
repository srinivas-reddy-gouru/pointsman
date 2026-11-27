package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.identity.ApiKeyRepository;
import dev.pointsman.gateway.identity.OrganizationRepository;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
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
 * full provisioning lifecycle (create organization → issue key → list → revoke; create/list
 * accounts), run against the booted app with an in-memory H2 database (the {@code test} profile).
 *
 * <p>Also covers the role + method-security behaviour: TENANT_ADMIN can operate on their own org's
 * keys but not on other orgs', and VIEWER is restricted to reads. (Ported from the legacy
 * {@code /admin/tenants} surface at the cutover — the scoping semantics are identical, enforced
 * against {@code authentication.principal.orgId}.)
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@org.springframework.context.annotation.Import(dev.pointsman.gateway.testsupport.CounterStorePresentConfig.class)
class AdminApiIntegrationTest {

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    AdminAccountRepository users;
    @Autowired
    OrganizationRepository orgs;
    @Autowired
    ApiKeyRepository keys;
    @Autowired
    PasswordEncoder passwordEncoder;
    @Autowired
    dev.pointsman.gateway.tenancy.AdminAuditEventRepository audits;

    @BeforeEach
    void seedAdmin() {
        // Isolate each test: no leftover rows, exactly one known admin to authenticate as.
        audits.deleteAll();
        keys.deleteAll();
        orgs.deleteAll();
        users.deleteAll();
        users.save(new AdminAccount("admin", passwordEncoder.encode("Fixture-pw-password"), Role.ADMIN));
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private TestRestTemplate asAdmin() {
        return rest.withBasicAuth("admin", "Fixture-pw-password");
    }

    @Test
    void rejectsUnauthenticatedAccess() {
        assertThat(rest.getForEntity(url("/admin/organizations"), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void rejectsDisabledAdmin() {
        AdminAccount ghost = new AdminAccount("ghost", passwordEncoder.encode("pw2"), Role.ADMIN);
        ghost.setEnabled(false);
        users.save(ghost);
        assertThat(rest.withBasicAuth("ghost", "pw2").getForEntity(url("/admin/organizations"), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @SuppressWarnings("unchecked")
    void fullProvisioningLifecycle() {
        TestRestTemplate admin = asAdmin();

        // 1. Create an organization.
        var orgResp = admin.postForEntity(url("/admin/organizations"), Map.of("name", "Acme Corp"), Map.class);
        assertThat(orgResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String orgId = (String) orgResp.getBody().get("id");
        assertThat(orgId).isNotBlank();

        // 2. Issue a scoped key — the raw secret is returned exactly once.
        var keyResp = admin.postForEntity(url("/admin/organizations/" + orgId + "/keys"),
                Map.of("label", "prod-backend", "kind", "service", "allowed_models", List.of("gpt-4o-mini")), Map.class);
        assertThat(keyResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> issued = keyResp.getBody();
        assertThat((String) issued.get("key")).startsWith("pointsman_test_");
        // The prefix is "<brand>_<env>_" + 8 hex of the credential id - DERIVED, not a magic 18.
        // The brand rename moved this from 18 to 23 and the hardcoded number was how it surfaced;
        // deriving it means the next brand or environment change fails on something real instead.
        assertThat((String) issued.get("key_prefix"))
                .hasSize("pointsman_test_".length() + 8)
                .startsWith("pointsman_test_");   // the credential id, never the secret
        assertThat((String) issued.get("label")).isEqualTo("prod-backend");
        assertThat((List<String>) issued.get("allowed_models")).containsExactly("gpt-4o-mini");
        String keyId = (String) issued.get("id");

        // 3. List keys — the raw secret is NEVER present in a listing, only the display prefix.
        //    Slice 1a: the keys list is now the paginated page envelope; rows live under "items".
        var listResp = admin.getForEntity(url("/admin/organizations/" + orgId + "/keys"), Map.class);
        assertThat(listResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        List<Map<String, Object>> listed = (List<Map<String, Object>>) listResp.getBody().get("items");
        assertThat(listed).hasSize(1);
        assertThat(listed.get(0)).containsKey("key_prefix").doesNotContainKey("key");
        assertThat(listed.get(0).get("status")).isEqualTo("ACTIVE");

        // 4. Revoke the key — 204, and it now reads back as REVOKED.
        var deleteResp = admin.exchange(url("/admin/keys/" + keyId),
                org.springframework.http.HttpMethod.DELETE, null, Void.class);
        assertThat(deleteResp.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        List<Map<String, Object>> afterRevoke = (List<Map<String, Object>>)
                admin.getForEntity(url("/admin/organizations/" + orgId + "/keys"), Map.class).getBody().get("items");
        assertThat(afterRevoke.get(0).get("status")).isEqualTo("REVOKED");

        // 5. Create a second admin account — the listing never exposes a password hash.
        var userResp = admin.postForEntity(url("/admin/users"),
                Map.of("username", "alice", "password", "Fixture-alice-pw-password"), Map.class);
        assertThat(userResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(userResp.getBody().get("role")).isEqualTo("ADMIN");
        assertThat(userResp.getBody().get("org_id")).isNull();   // global ADMIN

        List<Map<String, Object>> allUsers = admin.getForEntity(url("/admin/users"), List.class).getBody();
        assertThat(allUsers).extracting(u -> u.get("username")).contains("admin", "alice");
        assertThat(allUsers).allSatisfy(u -> assertThat(u).doesNotContainKey("password_hash"));

        // 6. Every mutation above left an audit row attributed to the authenticated admin, and the
        //    trail is readable (ADMIN-only) with target filtering.
        List<Map<String, Object>> keyTrail =
                admin.getForEntity(url("/admin/audit?target=" + keyId), List.class).getBody();
        assertThat(keyTrail).extracting(e -> e.get("action"))
                .containsExactly("key.revoke", "key.issue");             // newest first
        assertThat(keyTrail).allSatisfy(e -> assertThat(e.get("actor")).isEqualTo("admin"));

        List<Map<String, Object>> fullTrail = admin.getForEntity(url("/admin/audit"), List.class).getBody();
        assertThat(fullTrail).extracting(e -> e.get("action"))
                .contains("org.create", "key.issue", "key.revoke", "account.create");
        assertThat(rest.getForEntity(url("/admin/audit"), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);                     // trail itself is ADMIN-only
    }

    @Test
    void issuingKeyForUnknownOrgReturns404() {
        var resp = asAdmin().postForEntity(
                url("/admin/organizations/" + UUID.randomUUID() + "/keys"), Map.of("kind", "service"), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void duplicateUsernameReturns409() {
        var resp = asAdmin().postForEntity(url("/admin/users"),
                Map.of("username", "admin", "password", "Fixture-whatever-password"), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    @SuppressWarnings("unchecked")
    void tenantAdminCanIssueAndListKeysForOwnOrg() {
        // ADMIN creates an org and a TENANT_ADMIN for it.
        var orgResp = asAdmin().postForEntity(url("/admin/organizations"),
                Map.of("name", "Widget Co"), Map.class);
        String orgId = (String) orgResp.getBody().get("id");

        asAdmin().postForEntity(url("/admin/users"),
                Map.of("username", "ta-alice", "password", "Fixture-ta-pw-password",
                        "role", "TENANT_ADMIN", "org_id", orgId),
                Map.class);

        TestRestTemplate taAlice = rest.withBasicAuth("ta-alice", "Fixture-ta-pw-password");

        // TENANT_ADMIN can issue a key for their own org.
        var keyResp = taAlice.postForEntity(url("/admin/organizations/" + orgId + "/keys"),
                Map.of("label", "my-key", "kind", "service"), Map.class);
        assertThat(keyResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        // TENANT_ADMIN can list keys for their own org (paginated page envelope).
        var listResp = taAlice.getForEntity(url("/admin/organizations/" + orgId + "/keys"), Map.class);
        assertThat(listResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>) listResp.getBody().get("items")).hasSize(1);
    }

    @Test
    void tenantAdminCannotIssueKeysForAnotherOrg() {
        // Create two orgs.
        var o1Resp = asAdmin().postForEntity(url("/admin/organizations"), Map.of("name", "Org 1"), Map.class);
        String o1Id = (String) o1Resp.getBody().get("id");
        var o2Resp = asAdmin().postForEntity(url("/admin/organizations"), Map.of("name", "Org 2"), Map.class);
        String o2Id = (String) o2Resp.getBody().get("id");

        // TENANT_ADMIN scoped to Org 1.
        asAdmin().postForEntity(url("/admin/users"),
                Map.of("username", "ta-o1", "password", "Fixture-pw-password",
                        "role", "TENANT_ADMIN", "org_id", o1Id),
                Map.class);

        TestRestTemplate ta = rest.withBasicAuth("ta-o1", "Fixture-pw-password");

        // Attempting to issue a key on Org 2 must be forbidden (403).
        var resp = ta.postForEntity(url("/admin/organizations/" + o2Id + "/keys"), Map.of(), Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void viewerCanListKeysForOwnOrgButNotCreateThem() {
        var orgResp = asAdmin().postForEntity(url("/admin/organizations"),
                Map.of("name", "View Only Co"), Map.class);
        String orgId = (String) orgResp.getBody().get("id");

        // Seed one key so the list is non-empty.
        asAdmin().postForEntity(url("/admin/organizations/" + orgId + "/keys"),
                Map.of("label", "existing", "kind", "service"), Map.class);

        asAdmin().postForEntity(url("/admin/users"),
                Map.of("username", "viewer-bob", "password", "Fixture-bob-pw-password",
                        "role", "VIEWER", "org_id", orgId),
                Map.class);

        TestRestTemplate bob = rest.withBasicAuth("viewer-bob", "Fixture-bob-pw-password");

        // VIEWER can list keys for their org (paginated page envelope).
        var listResp = bob.getForEntity(url("/admin/organizations/" + orgId + "/keys"), Map.class);
        assertThat(listResp.getStatusCode()).isEqualTo(HttpStatus.OK);

        // VIEWER cannot issue keys.
        var issueResp = bob.postForEntity(url("/admin/organizations/" + orgId + "/keys"), Map.of(), Map.class);
        assertThat(issueResp.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @SuppressWarnings("unchecked")
    void rotationReturnsTheNewKeyOnceAndIsScopedLikeIssuance() {
        // ADMIN creates an org, a key under it, and a TENANT_ADMIN for the org.
        var orgResp = asAdmin().postForEntity(url("/admin/organizations"), Map.of("name", "Rotate Co"), Map.class);
        String orgId = (String) orgResp.getBody().get("id");
        var keyResp = asAdmin().postForEntity(url("/admin/organizations/" + orgId + "/keys"),
                Map.of("label", "rotate-me", "kind", "service"), Map.class);
        String keyId = (String) keyResp.getBody().get("id");
        asAdmin().postForEntity(url("/admin/users"),
                Map.of("username", "ta-rot", "password", "Fixture-pw-password", "role", "TENANT_ADMIN", "org_id", orgId),
                Map.class);

        // The org's own TENANT_ADMIN can rotate it — the response is the standard issuance contract.
        var rotated = rest.withBasicAuth("ta-rot", "Fixture-pw-password")
                .postForEntity(url("/admin/keys/" + keyId + "/rotate"), Map.of("grace_hours", 1), Map.class);
        assertThat(rotated.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat((String) rotated.getBody().get("key")).startsWith("pointsman_test_");
        assertThat(rotated.getBody().get("label")).isEqualTo("rotate-me");
        String newKeyId = (String) rotated.getBody().get("id");
        assertThat(newKeyId).isNotEqualTo(keyId);

        // A TENANT_ADMIN of ANOTHER org gets 404 — byte-identical in shape to a nonexistent key, so
        // cross-tenant probing cannot confirm that a key id exists outside the caller's org.
        asAdmin().postForEntity(url("/admin/users"),
                Map.of("username", "ta-other-rot", "password", "Fixture-pw-password",
                        "role", "TENANT_ADMIN", "org_id", UUID.randomUUID().toString()),
                Map.class);
        var otherTa = rest.withBasicAuth("ta-other-rot", "Fixture-pw-password");
        String missingId = UUID.randomUUID().toString();
        var foreign = otherTa.postForEntity(url("/admin/keys/" + newKeyId + "/rotate"), Map.of(), Map.class);
        var missing = otherTa.postForEntity(url("/admin/keys/" + missingId + "/rotate"), Map.of(), Map.class);
        assertThat(foreign.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        Map<String, Object> foreignErr = (Map<String, Object>) foreign.getBody().get("error");
        Map<String, Object> missingErr = (Map<String, Object>) missing.getBody().get("error");
        assertThat(foreignErr.get("type")).isEqualTo(missingErr.get("type"));   // not_found_error
        // Identical message shape modulo the id the caller supplied — no distinguishing signal.
        assertThat(foreignErr.get("message")).isEqualTo("unknown key " + newKeyId);
        assertThat(missingErr.get("message")).isEqualTo("unknown key " + missingId);

        // Rotating a non-ACTIVE key is 409, consistent with the status model.
        asAdmin().exchange(url("/admin/keys/" + keyId), org.springframework.http.HttpMethod.DELETE,
                null, Void.class);   // the OLD key: revoke it
        var conflict = asAdmin().postForEntity(url("/admin/keys/" + keyId + "/rotate"), Map.of(), Map.class);
        assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    /**
     * M-REVOKE-TENANT-SCOPED (UI-honesty cleanup): revoke is scoped like rotation — a key inside a
     * tenant's org is inside their boundary (they issue, rotate, and limit it; operator-only revoke was
     * the anomaly the drill's Revoke button exposed as a lying control). Own-org → 204; a foreign-org
     * key → 404 byte-identical to a missing one (no cross-tenant probe). Mutation: drop the
     * {@code keyScope.requireVisibleToPrincipal} check → the cross-org revoke succeeds → red.
     */
    @Test
    void revokeIsTenantScopedLikeRotation() {
        var orgResp = asAdmin().postForEntity(url("/admin/organizations"), Map.of("name", "Revoke Co"), Map.class);
        String orgId = (String) orgResp.getBody().get("id");
        var keyResp = asAdmin().postForEntity(url("/admin/organizations/" + orgId + "/keys"),
                Map.of("label", "revoke-me", "kind", "service"), Map.class);
        String keyId = (String) keyResp.getBody().get("id");
        asAdmin().postForEntity(url("/admin/users"),
                Map.of("username", "ta-rev", "password", "Fixture-pw-password", "role", "TENANT_ADMIN", "org_id", orgId),
                Map.class);
        asAdmin().postForEntity(url("/admin/users"),
                Map.of("username", "ta-other-rev", "password", "Fixture-pw-password",
                        "role", "TENANT_ADMIN", "org_id", UUID.randomUUID().toString()),
                Map.class);

        // A TENANT_ADMIN of ANOTHER org: 404, identical in shape to a nonexistent key.
        var foreign = rest.withBasicAuth("ta-other-rev", "Fixture-pw-password").exchange(
                url("/admin/keys/" + keyId), org.springframework.http.HttpMethod.DELETE, null, Map.class);
        assertThat(foreign.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        var missing = rest.withBasicAuth("ta-other-rev", "Fixture-pw-password").exchange(
                url("/admin/keys/" + UUID.randomUUID()), org.springframework.http.HttpMethod.DELETE, null, Map.class);
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // The org's OWN TENANT_ADMIN revokes it — 204, and the key is gone for real (a re-revoke 409s
        // under the status model, proving the first call bit).
        var own = rest.withBasicAuth("ta-rev", "Fixture-pw-password").exchange(
                url("/admin/keys/" + keyId), org.springframework.http.HttpMethod.DELETE, null, Void.class);
        assertThat(own.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        var again = rest.withBasicAuth("ta-rev", "Fixture-pw-password").postForEntity(
                url("/admin/keys/" + keyId + "/rotate"), Map.of(), Map.class);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);   // REVOKED → rotation refuses
    }

    @Test
    void usageSummaryIsOrgScoped() {
        var orgResp = asAdmin().postForEntity(url("/admin/organizations"),
                Map.of("name", "Usage Co", "max_budget", 100), Map.class);
        String orgId = (String) orgResp.getBody().get("id");

        // ADMIN reads any org's summary; a TENANT_ADMIN of ANOTHER org is forbidden.
        var summary = asAdmin().getForEntity(url("/admin/usage?org=" + orgId), Map.class);
        assertThat(summary.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(summary.getBody().get("orgName")).isEqualTo("Usage Co");

        asAdmin().postForEntity(url("/admin/users"),
                Map.of("username", "ta-other", "password", "Fixture-pw-password",
                        "role", "TENANT_ADMIN", "org_id", UUID.randomUUID().toString()),
                Map.class);
        var forbidden = rest.withBasicAuth("ta-other", "Fixture-pw-password")
                .getForEntity(url("/admin/usage?org=" + orgId), Map.class);
        assertThat(forbidden.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void accountDisableRejectsTheSignedInAdministratorOverHttp() throws Exception {
        var account = users.findByUsername("admin").orElseThrow();
        var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url("/admin/users/" + account.getId())))
                .header("Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString("admin:Fixture-pw-password".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .header("Content-Type", "application/json")
                .method("PATCH", java.net.http.HttpRequest.BodyPublishers.ofString("{\"enabled\":false}"))
                .build();
        var response = java.net.http.HttpClient.newHttpClient().send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(409);
        assertThat(users.findById(account.getId()).orElseThrow().isEnabled()).isTrue();
    }

    @Test
    void accountPasswordValidationRejectsShortReplacementOverHttp() throws Exception {
        var account = users.findByUsername("admin").orElseThrow();
        var request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url("/admin/users/" + account.getId())))
                .header("Authorization", "Basic " + java.util.Base64.getEncoder().encodeToString("admin:Fixture-pw-password".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
                .header("Content-Type", "application/json")
                .method("PATCH", java.net.http.HttpRequest.BodyPublishers.ofString("{\"password\":\"short\"}"))
                .build();
        var response = java.net.http.HttpClient.newHttpClient().send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(passwordEncoder.matches("Fixture-pw-password", users.findById(account.getId()).orElseThrow().getPasswordHash())).isTrue();
    }
}
