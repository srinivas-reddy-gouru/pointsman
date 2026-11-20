package dev.pointsman.gateway.core.shadow;

import dev.pointsman.gateway.core.store.Derivation;
import dev.pointsman.gateway.identity.App;
import dev.pointsman.gateway.identity.AppRepository;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.identity.OrganizationRepository;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import dev.pointsman.gateway.tenancy.WorkspaceMembership;
import dev.pointsman.gateway.tenancy.WorkspaceMembershipRepository;
import dev.pointsman.gateway.tenancy.WorkspaceRole;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CORE-3b: with {@code pointsman.authz.core.decides=true}, the NEW model decides. Divergence is
 * CONSTRUCTED by editing the core tables directly underneath a healthy old world, so each
 * direction of authority is observable at the HTTP status level:
 *
 * <ul>
 *   <li>core grant revoked while the old membership row stands -> the request is now REFUSED
 *       (the new model's denial governs, the old allow is only a counted disagreement);</li>
 *   <li>core grant added that the old world never had -> the request is now ALLOWED;</li>
 *   <li>core principal deleted (a NOT_COMPARABLE evaluation) -> the OLD decision is served in
 *       BOTH directions, and the fallback is counted per gate - never silent.</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.authz.core.decides=true")
@ActiveProfiles("test")
class CoreFlipDecisionTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired OrganizationRepository orgs;
    @Autowired AppRepository apps;
    @Autowired WorkspaceMembershipRepository memberships;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired MeterRegistry meters;
    @Autowired DataSource dataSource;

    JdbcTemplate jdbc;

    UUID orgA, orgB;
    UUID wsX, wsZ;
    UUID ghostId;
    UUID memberId;
    UUID inviteeId;
    UUID wsAdminMembershipId;

    @BeforeEach
    void seedBothWorlds() {
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("delete from grants");
        jdbc.update("delete from principals");
        jdbc.update("delete from scopes");
        memberships.deleteAll();
        apps.deleteAll();
        orgs.deleteAll();
        accounts.deleteAll();

        orgA = orgs.save(new Organization("Org A")).getId();
        orgB = orgs.save(new Organization("Org B")).getId();
        wsX = apps.save(new App("ws-x", orgA)).getId();
        wsZ = apps.save(new App("ws-z", orgB)).getId();
        String pw = passwordEncoder.encode("pw");
        accounts.save(new AdminAccount("flip-ta", pw, Role.TENANT_ADMIN, orgA));
        AdminAccount ghost = accounts.save(new AdminAccount("flip-ghost", pw, Role.TENANT_ADMIN, orgA));
        ghostId = ghost.getId();
        AdminAccount wsAdmin = accounts.save(new AdminAccount("flip-wsadmin", pw, Role.VIEWER, orgA));
        AdminAccount member = accounts.save(new AdminAccount("flip-member", pw, Role.VIEWER, orgA));
        memberId = member.getId();
        inviteeId = accounts.save(new AdminAccount("flip-invitee", pw, Role.VIEWER, orgA)).getId();
        wsAdminMembershipId = memberships.save(
                new WorkspaceMembership(wsAdmin.getId(), wsX, WorkspaceRole.WORKSPACE_ADMIN)).getId();
        memberships.save(new WorkspaceMembership(memberId, wsX, WorkspaceRole.MEMBER));
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private double comparisons(String outcome) {
        return meters.counter("pointsman.shadow.authz.comparisons", "outcome", outcome).count();
    }

    private double fallbacks(String gate, String reason) {
        return meters.counter("pointsman.authz.core.fallback", "gate", gate, "reason", reason).count();
    }

    @Test
    @DisplayName("agreeing flows behave as before and are tallied: the reversed shadow still counts")
    void agreementStillCountedUnderFlip() {
        double agreeBefore = comparisons("agree");
        assertThat(rest.withBasicAuth("flip-ta", "pw")
                .getForEntity(url("/admin/apps/" + wsX + "/members"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(rest.withBasicAuth("flip-ta", "pw")
                .getForEntity(url("/admin/apps/" + wsZ + "/members"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(comparisons("agree")).isGreaterThanOrEqualTo(agreeBefore + 2);
    }

    @Test
    @DisplayName("core grant revoked under a standing old membership: the new model's DENIAL governs the response")
    void newModelDenialGoverns() {
        // the workspace admin's manage rights exist in BOTH worlds; revoke only the core side
        jdbc.update("update grants set revoked_at = ? where id = ?",
                Timestamp.from(Instant.now()), Derivation.membershipGrantId(wsAdminMembershipId));

        double disagreeBefore = comparisons("disagree");
        assertThat(rest.withBasicAuth("flip-wsadmin", "pw")
                .postForEntity(url("/admin/apps/" + wsX + "/members"),
                        Map.of("account_id", inviteeId.toString(), "workspace_role", "MEMBER"),
                        String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(comparisons("disagree")).isEqualTo(disagreeBefore + 1);
    }

    @Test
    @DisplayName("core grant the old world never had: the new model's ALLOW governs the response")
    void newModelAllowGoverns() {
        // a plain MEMBER never manages in the old world; hand the core an ADMIN grant at the app scope
        jdbc.update("insert into grants (id, principal_id, scope_id, role, source, expires_at, granted_by, created_at, revoked_at) "
                        + "values (?, ?, ?, 'ADMIN', 'DIRECT', null, null, ?, null)",
                UUID.randomUUID(), memberId, Derivation.appScopeId(wsX), Timestamp.from(Instant.now()));

        double disagreeBefore = comparisons("disagree");
        assertThat(rest.withBasicAuth("flip-member", "pw")
                .postForEntity(url("/admin/apps/" + wsX + "/members"),
                        Map.of("account_id", inviteeId.toString(), "workspace_role", "MEMBER"),
                        String.class).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        assertThat(comparisons("disagree")).isEqualTo(disagreeBefore + 1);
    }

    @Test
    @DisplayName("unprojected principal: the OLD decision is served in both directions and every fallback is counted per gate")
    void notComparableFallsBackToOldBothDirections() {
        // make the ghost invisible to the core: an unprojected principal cannot be evaluated
        jdbc.update("delete from grants where principal_id = ?", ghostId);
        jdbc.update("delete from principals where id = ?", ghostId);

        double visibleFallbacks = fallbacks("workspace.visible", "not_comparable");
        double disagreeBefore = comparisons("disagree");

        // allowed direction: the old world admits its TENANT_ADMIN, so 200 - not a denial
        assertThat(rest.withBasicAuth("flip-ghost", "pw")
                .getForEntity(url("/admin/apps/" + wsX + "/members"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);

        // denied direction: the old world refuses the foreign workspace, so 404 - not an allow
        assertThat(rest.withBasicAuth("flip-ghost", "pw")
                .getForEntity(url("/admin/apps/" + wsZ + "/members"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);

        assertThat(fallbacks("workspace.visible", "not_comparable"))
                .as("each visible-gate evaluation for the ghost fell back, counted")
                .isEqualTo(visibleFallbacks + 2);
        assertThat(comparisons("disagree"))
                .as("a fallback is not a disagreement")
                .isEqualTo(disagreeBefore);
    }
}
