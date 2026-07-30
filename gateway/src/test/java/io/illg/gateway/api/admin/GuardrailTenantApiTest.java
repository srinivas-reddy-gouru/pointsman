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
    @Autowired List<io.illg.gateway.guardrail.Guardrail> guardrails;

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

    /**
     * M-UNRULED-TENANT-REFUSED (structural). Driven by the DESCRIPTORS, not by a list of rule
     * names: every param declaring the UNRULED clamp is refused on the TENANT path, so a rule
     * added later with an UNRULED param is covered without editing this test.
     *
     * <p>Each value sent is SHAPE-VALID, so a 400 can only come from the refusal itself and not
     * from the shape validator behind it. Mutation: drop the {@code refuseUnruledParams} call in
     * {@code GuardrailTenantSettingsService.update} → the writes 204 → red.
     */
    @Test
    @DisplayName("M-UNRULED-TENANT-REFUSED: every UNRULED param is refused on the tenant path")
    void unruledParamsRefusedPerTenant() {
        List<String> checked = new java.util.ArrayList<>();
        for (io.illg.gateway.guardrail.Guardrail rule : guardrails) {
            for (io.illg.gateway.guardrail.ParamDescriptor d : rule.paramDescriptors()) {
                if (d.clamp() != io.illg.gateway.guardrail.ParamDescriptor.Clamp.UNRULED) {
                    continue;
                }
                Map<String, Object> body = new java.util.LinkedHashMap<>();
                body.put("enabled", true);
                body.put("mode", "enforce");
                body.put("params", Map.of(d.name(), shapeValidValue(d)));
                var res = rest.withBasicAuth("admin", "pw").exchange(
                        url("/admin/control/guardrails/" + rule.name() + "/tenant?org=" + ORG_A),
                        HttpMethod.PUT, new HttpEntity<>(body), String.class);
                assertThat(res.getStatusCode())
                        .as("%s.%s is stored per org and never read — the write must refuse",
                                rule.name(), d.name())
                        .isEqualTo(HttpStatus.BAD_REQUEST);
                assertThat(res.getBody()).as("the refusal names the param").contains(d.name());
                checked.add(rule.name() + "." + d.name());
            }
        }
        // the inventory the audit found: both PII rules' types, Azure's two, Mistral, OpenAI
        assertThat(checked).as("an UNRULED param that stopped being reachable here is a finding")
                .hasSize(6);
    }

    /**
     * The asymmetry, pinned as its own fact: the GLOBAL write of the same param still works,
     * because every one of these rules genuinely reads its global value. This is what a refusal
     * placed in the shared validator would break — the pin exists so that mistake fails loudly
     * rather than passing as "the lying control is fixed".
     */
    @Test
    @DisplayName("M-UNRULED-GLOBAL-ACCEPTED: the same param is still writable globally")
    void unruledParamsStillWritableGlobally() {
        var res = rest.withBasicAuth("admin", "pw").exchange(
                url("/admin/control/guardrails/pii"), HttpMethod.PUT,
                new HttpEntity<>(Map.of("enabled", true, "mode", "enforce",
                        "params", Map.of("types", List.of("EMAIL")))), String.class);
        assertThat(res.getStatusCode()).as("the operator's write is read by the data plane")
                .isIn(HttpStatus.NO_CONTENT, HttpStatus.OK);
    }

    /** A tenant write carrying only the facets it may set is unaffected by the refusal. */
    @Test
    @DisplayName("M-UNRULED-TENANT-REFUSED: enabled/mode-only tenant writes still succeed")
    void tenantFacetWriteStillSucceeds() {
        assertThat(putTenant("tenantA", ORG_A, Map.of("enabled", true, "mode", "monitor"))
                .getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
    }

    private static Object shapeValidValue(io.illg.gateway.guardrail.ParamDescriptor d) {
        return switch (d.shape()) {
            case STRING_SET -> List.of(firstMemberOr(d, "EMAIL"));
            case BOUNDED_INT -> d.min() == null ? 0 : d.min();
            case BOOL -> true;
            case ENUM -> firstMemberOr(d, "block");
            case URL -> "https://example.test/hook";
            case STRING -> "x";
        };
    }

    private static String firstMemberOr(io.illg.gateway.guardrail.ParamDescriptor d, String fallback) {
        return d.members() == null || d.members().isEmpty() ? fallback : d.members().get(0);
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
