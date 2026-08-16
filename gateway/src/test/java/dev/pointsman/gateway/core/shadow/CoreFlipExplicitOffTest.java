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
 * CORE-3b's opt-out pin (CORE-5: the flag is now set EXPLICITLY - the default became true, so
 * relying on it would silently assert the flipped path under a name that says otherwise. Every
 * property below is the one this class asserted before, unchanged):
 * with the flag off, the flip does not exist. The same constructed
 * core-side divergence that changes the response under {@code pointsman.authz.core.decides=true}
 * changes NOTHING here - the old check decides, the new model's contrary answer is only a
 * counted disagreement, and the fallback counter (a flip-path concept) never moves. This is
 * the mutation partner for a decide() that ignores its flag in either direction.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.authz.core.decides=false")
@ActiveProfiles("test")
class CoreFlipExplicitOffTest {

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

    UUID orgA;
    UUID wsX;
    UUID inviteeId;
    UUID wsAdminMembershipId;
    UUID ghostId;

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
        wsX = apps.save(new App("ws-x", orgA)).getId();
        String pw = passwordEncoder.encode("pw");
        AdminAccount ghost = accounts.save(new AdminAccount("off-ghost", pw, Role.TENANT_ADMIN, orgA));
        ghostId = ghost.getId();
        AdminAccount wsAdmin = accounts.save(new AdminAccount("off-wsadmin", pw, Role.VIEWER, orgA));
        inviteeId = accounts.save(new AdminAccount("off-invitee", pw, Role.VIEWER, orgA)).getId();
        wsAdminMembershipId = memberships.save(
                new WorkspaceMembership(wsAdmin.getId(), wsX, WorkspaceRole.WORKSPACE_ADMIN)).getId();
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
    @DisplayName("flag off (explicit): the old decision stands against a divergent core, which is only a counted disagreement")
    void oldDecidesDespiteDivergentCore() {
        jdbc.update("update grants set revoked_at = ? where id = ?",
                Timestamp.from(Instant.now()), Derivation.membershipGrantId(wsAdminMembershipId));

        double disagreeBefore = comparisons("disagree");
        assertThat(rest.withBasicAuth("off-wsadmin", "pw")
                .postForEntity(url("/admin/apps/" + wsX + "/members"),
                        Map.of("account_id", inviteeId.toString(), "workspace_role", "MEMBER"),
                        String.class).getStatusCode())
                .as("the old world still admits its workspace admin - the flip is OFF")
                .isEqualTo(HttpStatus.CREATED);
        assertThat(comparisons("disagree")).isEqualTo(disagreeBefore + 1);
    }

    @Test
    @DisplayName("flag off (explicit): not-comparable is a comparison outcome, never a fallback - the fallback counter belongs to the flip")
    void fallbackCounterNeverMovesWhenOldDecides() {
        jdbc.update("delete from grants where principal_id = ?", ghostId);
        jdbc.update("delete from principals where id = ?", ghostId);

        double fallbackBefore = fallbacks("workspace.visible", "not_comparable");
        double notComparableBefore = comparisons("not_comparable");
        assertThat(rest.withBasicAuth("off-ghost", "pw")
                .getForEntity(url("/admin/apps/" + wsX + "/members"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(comparisons("not_comparable")).isGreaterThan(notComparableBefore);
        assertThat(fallbacks("workspace.visible", "not_comparable")).isEqualTo(fallbackBefore);
    }
}
