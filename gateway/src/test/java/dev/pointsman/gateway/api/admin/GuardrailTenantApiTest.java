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
        properties = "pointsman.test.context-fork=guardrail-tenant")
@ActiveProfiles("test")
class GuardrailTenantApiTest {

    private static final UUID ORG_A = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final UUID ORG_B = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");

    /**
     * THE STRUCTURAL PROBE: a rule the projection has NEVER heard of, declaring a MIN-clamped
     * param whose default references its own boot value. Finding 4 recurred at a layer nobody was
     * looking at precisely because coverage was per-known-rule; this bean is the rule that did
     * not exist when any projection code was written.
     */
    @org.springframework.boot.test.context.TestConfiguration
    static class UnheardOfRule {
        @org.springframework.context.annotation.Bean
        dev.pointsman.gateway.guardrail.Guardrail projectionProbe() {
            return new dev.pointsman.gateway.guardrail.Guardrail() {
                private final int bootMax = 70;   // the read path such a rule would fall back to
                @Override public String name() { return "projection-probe"; }
                @Override public boolean enabled() { return false; }   // never in traffic's way
                @Override public java.util.Set<dev.pointsman.gateway.guardrail.Stage> stages() {
                    return java.util.Set.of(dev.pointsman.gateway.guardrail.Stage.INPUT);
                }
                @Override public java.util.List<dev.pointsman.gateway.guardrail.ParamDescriptor> paramDescriptors() {
                    return java.util.List.of(dev.pointsman.gateway.guardrail.ParamDescriptor
                            .boundedInt("max", 0, 1000, dev.pointsman.gateway.guardrail.ParamDescriptor.Clamp.MIN)
                            .withDefault(bootMax));
                }
                @Override public dev.pointsman.gateway.guardrail.GuardrailDecision inspect(
                        dev.pointsman.gateway.guardrail.GuardrailContext ctx) {
                    return dev.pointsman.gateway.guardrail.GuardrailDecision.ALLOW;
                }
            };
        }
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository users;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired List<dev.pointsman.gateway.guardrail.Guardrail> guardrails;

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
        for (dev.pointsman.gateway.guardrail.Guardrail rule : guardrails) {
            for (dev.pointsman.gateway.guardrail.ParamDescriptor d : rule.paramDescriptors()) {
                if (d.clamp() != dev.pointsman.gateway.guardrail.ParamDescriptor.Clamp.UNRULED) {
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

    private static Object shapeValidValue(dev.pointsman.gateway.guardrail.ParamDescriptor d) {
        return switch (d.shape()) {
            case STRING_SET -> List.of(firstMemberOr(d, "EMAIL"));
            case BOUNDED_INT -> d.min() == null ? 0 : d.min();
            case BOOL -> true;
            case ENUM -> firstMemberOr(d, "block");
            case URL -> "https://example.test/hook";
            case STRING -> "x";
        };
    }

    private static String firstMemberOr(dev.pointsman.gateway.guardrail.ParamDescriptor d, String fallback) {
        return d.members() == null || d.members().isEmpty() ? fallback : d.members().get(0);
    }

    /**
     * THE PROJECTION-AGREEMENT PIN. The effective-params view must report the CLAMPED maximum,
     * the same number the engine applies - not the global one.
     *
     * <p>Its absence is why finding 4 existed: the projection was a frozen switch over rule
     * names, the count rules were never in it, and nothing anywhere asserted that this surface and
     * the eval loop agree. A previous session reverted the projection to that switch and the whole
     * suite stayed green, which is what proved the coverage gap rather than a flaky mutation.
     *
     * <p>char-count ships with max unset (0 = no ceiling), so this also exercises the sentinel:
     * before it, min(0, 4000) resolved to 0 and BOTH the engine and this view reported "unlimited".
     */
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("M-PROJECTION-AGREES: the effective view reports the clamped max, not the global one")
    void effectiveViewReportsTheClampedMaxForACountRule() {
        var written = rest.withBasicAuth("admin", "pw").exchange(
                url("/admin/control/guardrails/char-count/tenant?org=" + ORG_A),
                HttpMethod.PUT,
                new HttpEntity<>(Map.of("enabled", true, "mode", "enforce", "params", Map.of("max", 4000))),
                String.class);
        assertThat(written.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);

        List<Map<String, Object>> view = rest.withBasicAuth("admin", "pw").exchange(
                url("/admin/control/guardrails/tenant?org=" + ORG_A), HttpMethod.GET,
                null, List.class).getBody();
        Map<String, Object> row = view.stream()
                .filter(r -> "char-count".equals(r.get("rule"))).findFirst().orElseThrow();

        // adapted to the current row shape: FacetView nests values under "params"
        Map<String, Object> global = (Map<String, Object>) ((Map<String, Object>) row.get("global")).get("params");
        Map<String, Object> effective = (Map<String, Object>) ((Map<String, Object>) row.get("effective")).get("params");

        assertThat(((Number) global.get("max")).intValue())
                .as("the operator ceiling is unset - the shipped default")
                .isEqualTo(0);
        assertThat(((Number) effective.get("max")).intValue())
                .as("the view must show the tenant's ceiling, which is what the engine enforces - "
                        + "showing the global 0 here is the surface disagreeing with the engine")
                .isEqualTo(4000);
    }

    /**
     * THE STRUCTURAL PIN, on the probe bean above: a rule the supplying method has never heard
     * of, carrying declared descriptors, has its parameters appear - global from its declared
     * default, effective CLAMPED through the resolver - without any change to that method. This
     * is what stops a third occurrence of the frozen-switch defect: coverage no longer depends
     * on anyone remembering to teach the projection about a rule.
     */
    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("M-UNHEARD-OF-RULE: a brand-new rule's declared params appear, clamped, with no projection edit")
    void unheardOfRulesParamsAppearWithoutAProjectionEdit() {
        var written = rest.withBasicAuth("admin", "pw").exchange(
                url("/admin/control/guardrails/projection-probe/tenant?org=" + ORG_A),
                HttpMethod.PUT,
                new HttpEntity<>(Map.of("enabled", true, "mode", "enforce", "params", Map.of("max", 7))),
                String.class);
        assertThat(written.getStatusCode()).as("body: %s", written.getBody()).isEqualTo(HttpStatus.NO_CONTENT);

        List<Map<String, Object>> view = rest.withBasicAuth("admin", "pw").exchange(
                url("/admin/control/guardrails/tenant?org=" + ORG_A), HttpMethod.GET,
                null, List.class).getBody();
        Map<String, Object> row = view.stream()
                .filter(r -> "projection-probe".equals(r.get("rule"))).findFirst().orElseThrow();

        Map<String, Object> global = (Map<String, Object>) ((Map<String, Object>) row.get("global")).get("params");
        Map<String, Object> effective = (Map<String, Object>) ((Map<String, Object>) row.get("effective")).get("params");

        assertThat(((Number) global.get("max")).intValue())
                .as("the DECLARED default surfaces - the supplying method was never taught this rule")
                .isEqualTo(70);
        assertThat(((Number) effective.get("max")).intValue())
                .as("and the declared MIN clamp applies to it - both switches would have to be "
                        + "hand-extended for this rule under the old shape")
                .isEqualTo(7);
    }

    /**
     * V29: NOTHING REFERENCES THE RETIRED RULE. allowed-models retired into the identity
     * allow-set; what must hold on this surface is total absence - no effective-config entry, no
     * tenant-view row, and a write refused as an UNKNOWN rule (not accepted into a store nothing
     * reads, which would be the lying control coming back with a persistence layer).
     */
    @Test
    @DisplayName("V29: nothing references allowed-models - absent from both surfaces, writes refused as unknown")
    void retiredRuleIsUnreferenced() {
        String effective = rest.withBasicAuth("admin", "pw")
                .getForEntity(url("/admin/control/effective"), String.class).getBody();
        assertThat(effective).doesNotContain("allowed-models");

        List<Map<String, Object>> view = rest.withBasicAuth("admin", "pw").exchange(
                url("/admin/control/guardrails/tenant?org=" + ORG_A), HttpMethod.GET,
                null, List.class).getBody();
        assertThat(view).noneMatch(r -> "allowed-models".equals(r.get("rule")));

        var write = rest.withBasicAuth("admin", "pw").exchange(
                url("/admin/control/guardrails/allowed-models/tenant?org=" + ORG_A),
                HttpMethod.PUT,
                new HttpEntity<>(Map.of("enabled", true, "mode", "enforce",
                        "params", Map.of("models", List.of("gpt-4o")))),
                String.class);
        assertThat(write.getStatusCode()).as("an unknown rule, not a silently-stored one")
                .isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(write.getBody()).contains("unknown guardrail");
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
