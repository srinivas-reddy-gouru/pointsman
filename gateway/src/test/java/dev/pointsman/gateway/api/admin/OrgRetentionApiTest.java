package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.IdentityAdminService.LimitSpec;
import dev.pointsman.gateway.identity.OrganizationRepository;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.AdminAuditEventRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Retention-a — {@code PUT /admin/organizations/{id}/retention}, the tenant retention write surface.
 * H2 fast path (no purge here — the purge itself is PG-proven in {@code RetentionServiceTest}).
 *
 * <ul>
 *   <li><b>M-FLOOR-REJECTED</b> — a value below the 30-day floor is a 400 NAMING the floor, and the
 *       stored value is untouched. Reject, never clamp: a clamped write is a lying write (the V21
 *       {@code budget_window} rule — configured must equal effective). Mutation: drop the floor check,
 *       or clamp instead of reject → red.</li>
 *   <li><b>the boundary is IN</b> — exactly 30 is accepted (floor means ≥, not >).</li>
 *   <li><b>null = default</b> — null clears to the gateway default and the response says so honestly
 *       (a null {@code retention_days}, not a fabricated 365 — the default lives in config, not in
 *       this org's row).</li>
 *   <li><b>operator-only</b> — TENANT_ADMIN gets 403 even for their OWN org (same scope as the org
 *       limits PUT it sits beside; retention-b may loosen this deliberately, never by accident).</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.test.context-fork=org-retention",
        // retention-b1: flag ≠ degraded on purpose — the per-knob-distinct pin must prove the wire
        // serves two values, not one merged coincidence
        "pointsman.retention.guardrail-degraded-days=120",
})
@ActiveProfiles("test")
class OrgRetentionApiTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired org.springframework.security.crypto.password.PasswordEncoder passwordEncoder;
    @Autowired IdentityAdminService identityAdmin;
    @Autowired OrganizationRepository orgs;
    @Autowired AdminAuditEventRepository audits;

    private UUID orgId;

    @BeforeEach
    void seed() {
        accounts.deleteAll();
        accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
        orgId = identityAdmin.createOrganization("Acme", LimitSpec.NONE).getId();
        accounts.save(new AdminAccount("tenant", passwordEncoder.encode("pw"), Role.TENANT_ADMIN, orgId));
    }

    @Test
    @DisplayName("M-FLOOR-REJECTED: 29 days is a 400 naming the 30-day floor — and the stored value is untouched")
    void belowFloorIsRejectedNotClamped() {
        ResponseEntity<Map<String, Object>> r = put("admin", days(29));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(r.getBody().toString())
                .contains("retention_days")
                .contains("30");   // the message names the floor, not a bare "invalid"
        assertThat(orgs.findById(orgId).orElseThrow().getRetentionDays())
                .as("a rejected write stores NOTHING — not a clamped 30").isNull();
    }

    @Test
    @DisplayName("exactly 30 is accepted (the floor is inclusive) and echoed back")
    void floorBoundaryIsIn() {
        ResponseEntity<Map<String, Object>> r = put("admin", days(30));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody().get("retention_days")).isEqualTo(30);
        assertThat(orgs.findById(orgId).orElseThrow().getRetentionDays()).isEqualTo(30);
    }

    @Test
    @DisplayName("null clears to the gateway default — stored as null, echoed as null (the default lives in config)")
    void nullMeansDefault() {
        assertThat(put("admin", days(400)).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<Map<String, Object>> r = put("admin", days(null));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody().get("retention_days")).isNull();
        assertThat(orgs.findById(orgId).orElseThrow().getRetentionDays()).isNull();
    }

    // Retention-b (RULED): the old `tenantAdminIsForbidden` pin — which itself said "retention-b
    // may loosen this deliberately, never by accident" — is CONSCIOUSLY RETIRED by that exact
    // deliberate ruling. Its successors are the three widened-write pins below.

    @Test
    @DisplayName("retention-b: a TENANT_ADMIN writes their OWN org's retention (the widening, ruled)")
    void tenantWritesOwnOrg() {
        ResponseEntity<Map<String, Object>> r = put("tenant", days(60));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(orgs.findById(orgId).orElseThrow().getRetentionDays()).isEqualTo(60);
    }

    @Test
    @DisplayName("retention-b M-CROSS-ORG-ISOLATION: a foreign org's retention is REJECTED 403, never scoped down — and nothing is stored")
    void foreignOrgIsRejectedNotScoped() {
        UUID other = identityAdmin.createOrganization("Other", LimitSpec.NONE).getId();
        accounts.save(new AdminAccount("outsider", passwordEncoder.encode("pw"), Role.TENANT_ADMIN, other));
        assertThat(put("outsider", days(60)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(orgs.findById(orgId).orElseThrow().getRetentionDays()).isNull();
    }

    @Test
    @DisplayName("retention-b M-CEILING-REJECTED: above tenant-max-days is a 400 naming the RANGE; the boundary is in; stored value untouched")
    void aboveCeilingIsRejectedNotClamped() {
        ResponseEntity<Map<String, Object>> r = put("tenant", days(3651));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(r.getBody().toString()).contains("3650").contains("between 30 and 3650");
        assertThat(orgs.findById(orgId).orElseThrow().getRetentionDays()).isNull();

        assertThat(put("tenant", days(3650)).getStatusCode())
                .as("the ceiling is inclusive").isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("the write is audited (org.update_retention) with the ACTUAL actor — a tenant change is distinguishable from an operator one")
    void writeIsAuditedWithTheActor() {
        put("tenant", days(90));
        assertThat(audits.findAll())
                .anyMatch(e -> "org.update_retention".equals(e.getAction())
                        && "tenant".equals(e.getActor()));
    }

    // ── retention-b1: the effective read ────────────────────────────────────────

    @Test
    @DisplayName("b1: defaulted state — configured null, defaulted true, the default resolved, the cap state server-side")
    void effectiveReadDefaulted() {
        Map<String, Object> body = get("tenant").getBody();
        assertThat(body.get("configured")).isNull();
        assertThat(body.get("defaulted")).isEqualTo(true);
        assertThat(body.get("days")).isEqualTo(365);
        assertThat(body.get("floor")).isEqualTo(30);
        assertThat(body.get("max")).isEqualTo(3650);
        assertThat(body.get("spend_rollups_days")).isEqualTo(365);
        @SuppressWarnings("unchecked")
        Map<String, Object> routing = (Map<String, Object>) body.get("routing_decisions");
        assertThat(routing.get("days")).as("cap 30 bites the 365 default").isEqualTo(30);
        assertThat(routing.get("capped")).isEqualTo(true);
        assertThat(routing.get("cap_days")).isEqualTo(30);
    }

    @Test
    @DisplayName("b1: set state — configured echoes, defaulted false, spend follows the tenant value uncapped")
    void effectiveReadSet() {
        put("admin", days(400));
        Map<String, Object> body = get("tenant").getBody();
        assertThat(body.get("configured")).isEqualTo(400);
        assertThat(body.get("defaulted")).isEqualTo(false);
        assertThat(body.get("days")).isEqualTo(400);
        assertThat(body.get("spend_rollups_days")).as("budget_rollup is uncapped by ruling").isEqualTo(400);
    }

    @Test
    @DisplayName("b1 M-PER-KNOB-DISTINCT: the operator windows arrive one field per knob — flag 90 ≠ degraded 120 in this context")
    void operatorWindowsPerKnob() {
        @SuppressWarnings("unchecked")
        Map<String, Object> operator = (Map<String, Object>) get("tenant").getBody().get("operator");
        assertThat(operator.get("usage_events_days")).isEqualTo(730);
        assertThat(operator.get("guardrail_compliance_days")).isEqualTo(365);
        assertThat(operator.get("guardrail_flag_days")).isEqualTo(90);
        assertThat(operator.get("guardrail_degraded_days"))
                .as("a coincidence of values is not a shared meaning — served distinctly").isEqualTo(120);
    }

    @Test
    @DisplayName("b1 isolation: a foreign tenant's read is REJECTED 403, not scoped down")
    void effectiveReadIsolation() {
        UUID other = identityAdmin.createOrganization("Other2", LimitSpec.NONE).getId();
        accounts.save(new AdminAccount("outsider2", passwordEncoder.encode("pw"), Role.TENANT_ADMIN, other));
        assertThat(get("outsider2").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(get("admin").getStatusCode()).as("ADMIN reads any org").isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<Map<String, Object>> get(String user) {
        return rest.withBasicAuth(user, "pw").exchange(
                "http://localhost:" + port + "/admin/organizations/" + orgId + "/retention/effective",
                HttpMethod.GET, null,
                new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() { });
    }

    private static Map<String, Object> days(Integer v) {
        Map<String, Object> m = new HashMap<>();
        m.put("retention_days", v);   // HashMap: Map.of() can't carry the null case
        return m;
    }

    private ResponseEntity<Map<String, Object>> put(String user, Map<String, Object> body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return rest.withBasicAuth(user, "pw").exchange(
                "http://localhost:" + port + "/admin/organizations/" + orgId + "/retention",
                HttpMethod.PUT, new HttpEntity<>(body, h),
                new org.springframework.core.ParameterizedTypeReference<Map<String, Object>>() { });
    }
}
