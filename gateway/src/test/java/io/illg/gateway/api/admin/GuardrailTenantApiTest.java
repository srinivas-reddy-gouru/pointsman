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
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P5c — the tenant guardrail HTTP surface. The write is NOT the security boundary (the clamp is —
 * see {@code GuardrailResolverTest}); this pins the surface's two structural guarantees:
 * <ul>
 *   <li><b>M-TENANT-SCOPE</b>: a TENANT_ADMIN writes ONLY their own org. A cross-org PUT → 403
 *       (mutation: widen the gate to any TENANT_ADMIN → the cross-org write 204s → red). And the
 *       operator's {@code tenant_policy} lever is structurally absent from the tenant body — a
 *       stray {@code tenant_policy} in the JSON changes nothing (the global policy holds).</li>
 *   <li><b>M-0-NOT-UNCAPPED</b>: with no DB row, max-response-tokens' effective floor is the real
 *       32768 default and the operator-facing copy says 0 blocks all (NOT uncapped) — the safety
 *       ceiling can't silently read as "no limit" (mutation: fallback 0 / "uncapped" copy → red).</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "illg.test.context-fork=guardrail-tenant")
@ActiveProfiles("test")
class GuardrailTenantApiTest {

    private static final UUID ORG_A = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final UUID ORG_B = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository users;
    @Autowired PasswordEncoder passwordEncoder;

    @BeforeEach
    void seed() {
        users.deleteAll();
        users.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
        users.save(new AdminAccount("tenantA", passwordEncoder.encode("pw"), Role.TENANT_ADMIN, ORG_A));
        users.save(new AdminAccount("tenantB", passwordEncoder.encode("pw"), Role.TENANT_ADMIN, ORG_B));
    }

    @Test
    @DisplayName("M-TENANT-SCOPE: a TENANT_ADMIN writes only their own org (own → 204, cross-org → 403)")
    void tenantWritesOwnOrgOnly() {
        var own = putTenant("tenantA", ORG_A, Map.of("enabled", true, "mode", "enforce"));
        assertThat(own.getStatusCode()).as("own org").isEqualTo(HttpStatus.NO_CONTENT);

        var cross = putTenant("tenantA", ORG_B, Map.of("enabled", true, "mode", "enforce"));
        assertThat(cross.getStatusCode()).as("A cannot write B's org").isEqualTo(HttpStatus.FORBIDDEN);

        // ADMIN is global — may write any org
        var byAdmin = putTenant("admin", ORG_B, Map.of("enabled", true, "mode", "enforce"));
        assertThat(byAdmin.getStatusCode()).as("global admin").isEqualTo(HttpStatus.NO_CONTENT);
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("M-TENANT-SCOPE: the operator's tenant_policy lever is absent from the tenant body — a stray field is inert")
    void tenantCannotSetPolicy() {
        // tenantA sends a stray tenant_policy trying to unlock relaxation for itself
        var res = putTenant("tenantA", ORG_A,
                Map.of("enabled", true, "mode", "enforce", "tenant_policy", "tenant_may_relax"));
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);   // Jackson ignores the unknown field

        // the effective policy for pii is still the tighten_only default — the tenant never moved it
        List<Map<String, Object>> view = rest.withBasicAuth("tenantA", "pw").exchange(
                url("/admin/control/guardrails/tenant?org=" + ORG_A), HttpMethod.GET,
                null, List.class).getBody();
        Map<String, Object> pii = view.stream().filter(r -> "pii".equals(r.get("rule"))).findFirst().orElseThrow();
        assertThat(pii.get("tenant_policy")).as("tenant can't self-grant relaxation").isEqualTo("tighten_only");
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("M-0-NOT-UNCAPPED: no row → max-response-tokens floor is 32768, and the copy says 0 blocks all")
    void tokenCeilingIsNotUncapped() {
        // the tenant view carries the GLOBAL floor for each rule; with no DB row it's the real default
        List<Map<String, Object>> view = rest.withBasicAuth("admin", "pw").exchange(
                url("/admin/control/guardrails/tenant?org=" + ORG_A), HttpMethod.GET,
                null, List.class).getBody();
        Map<String, Object> mrt = view.stream()
                .filter(r -> "max-response-tokens".equals(r.get("rule"))).findFirst().orElseThrow();
        Map<String, Object> global = (Map<String, Object>) mrt.get("global");
        Map<String, Object> params = (Map<String, Object>) global.get("params");
        assertThat(params.get("max")).as("real default, NOT a 0 that reads as uncapped").isEqualTo(32768);

        // and the operator-facing description can't call 0 "uncapped"
        String effective = rest.withBasicAuth("admin", "pw")
                .getForEntity(url("/admin/control/effective"), String.class).getBody();
        int idx = effective.indexOf("max-response-tokens");
        String near = effective.substring(idx, Math.min(effective.length(), idx + 600));
        assertThat(near).contains("NOT uncapped");
        assertThat(near).doesNotContain("0 = uncapped");
    }

    private org.springframework.http.ResponseEntity<String> putTenant(String user, UUID org, Map<String, Object> body) {
        return rest.withBasicAuth(user, "pw").exchange(
                url("/admin/control/guardrails/pii/tenant?org=" + org),
                HttpMethod.PUT, new HttpEntity<>(body), String.class);
    }

    private String url(String p) {
        return "http://localhost:" + port + p;
    }
}
