package io.illg.gateway.api.admin;

import io.illg.gateway.identity.IdentityAdminService;
import io.illg.gateway.identity.IdentityAdminService.LimitSpec;
import io.illg.gateway.identity.OrganizationRepository;
import io.illg.gateway.tenancy.AdminAccount;
import io.illg.gateway.tenancy.AdminAccountRepository;
import io.illg.gateway.tenancy.AdminAuditEventRepository;
import io.illg.gateway.tenancy.Role;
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
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "illg.test.context-fork=org-retention")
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

    @Test
    @DisplayName("operator-only: a TENANT_ADMIN gets 403 even for their own org (matches the org limits PUT beside it)")
    void tenantAdminIsForbidden() {
        assertThat(put("tenant", days(60)).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(orgs.findById(orgId).orElseThrow().getRetentionDays()).isNull();
    }

    @Test
    @DisplayName("the write is audited (org.update_retention), same-tx like every org mutation")
    void writeIsAudited() {
        put("admin", days(90));
        assertThat(audits.findAll())
                .anyMatch(e -> "org.update_retention".equals(e.getAction()));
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
