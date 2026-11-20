package dev.pointsman.gateway.core.shadow;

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
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CORE-3a's COVERAGE PIN - this commit's real deliverable. CORE-2b's honest finding was that
 * the shadow's comparable coverage in the fast suite was ZERO BY CONSTRUCTION: every entity
 * is created at runtime, after V25 ran (over empty tables), so every comparison fell out as
 * NOT_COMPARABLE. Dual-write closes exactly that gap. This test creates the world the same
 * way every other test does - through the old repositories, at runtime - drives the same
 * three gates the licence pin drives, and asserts the comparisons are now COMPARABLE:
 * the agree counter advances on every flow, and the not-comparable and disagree counters do
 * not move at all.
 *
 * <p>Mutation partner: drop the membership branch from CoreDualWriteListener.created and the
 * WORKSPACE_ADMIN-invites flow DISAGREES, reddening this class. That flow is chosen
 * deliberately so the membership grant is the DECIDING grant: the workspace admin's base role
 * is only VIEWER, so the new model can reach ADMIN at the workspace solely through the
 * membership-projected grant - a flow where a same-org role also suffices would stay green
 * with the membership hook gone, and would pin nothing.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class RuntimeComparableCoverageTest {

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired OrganizationRepository orgs;
    @Autowired AppRepository apps;
    @Autowired WorkspaceMembershipRepository memberships;
    @Autowired PasswordEncoder passwordEncoder;
    @Autowired MeterRegistry meters;

    UUID orgA;
    UUID orgB;
    UUID wsX;
    UUID wsZ;
    UUID memberId;
    UUID inviteeId;

    @BeforeEach
    void seedAtRuntime() {
        memberships.deleteAll();
        apps.deleteAll();
        orgs.deleteAll();
        accounts.deleteAll();
        orgA = orgs.save(new Organization("Org A")).getId();
        orgB = orgs.save(new Organization("Org B")).getId();
        wsX = apps.save(new App("ws-x", orgA)).getId();
        wsZ = apps.save(new App("ws-z", orgB)).getId();
        String pw = passwordEncoder.encode("pw");
        accounts.save(new AdminAccount("cov-ta-a", pw, Role.TENANT_ADMIN, orgA));
        AdminAccount member = accounts.save(new AdminAccount("cov-member-x", pw, Role.VIEWER, orgA));
        memberId = member.getId();
        memberships.save(new WorkspaceMembership(memberId, wsX, WorkspaceRole.MEMBER));
        // base role VIEWER: manage rights come ONLY from the WORKSPACE_ADMIN membership
        AdminAccount wsAdmin = accounts.save(new AdminAccount("cov-wsadmin", pw, Role.VIEWER, orgA));
        memberships.save(new WorkspaceMembership(wsAdmin.getId(), wsX, WorkspaceRole.WORKSPACE_ADMIN));
        inviteeId = accounts.save(new AdminAccount("cov-invitee", pw, Role.VIEWER, orgA)).getId();
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private double outcome(String outcome) {
        return meters.counter("pointsman.shadow.authz.comparisons", "outcome", outcome).count();
    }

    private record Tally(double agree, double disagree, double notComparable) {
    }

    private Tally tally() {
        return new Tally(outcome("agree"), outcome("disagree"), outcome("not_comparable"));
    }

    /** Every comparison on the flow was comparable, agreed, and there was at least one. */
    private void assertComparableAgreement(Tally before, String flow) {
        Tally after = tally();
        assertThat(after.agree())
                .as("agree advances on flow: " + flow)
                .isGreaterThan(before.agree());
        assertThat(after.disagree())
                .as("no disagreement on flow: " + flow)
                .isEqualTo(before.disagree());
        assertThat(after.notComparable())
                .as("dual-write made flow comparable: " + flow)
                .isEqualTo(before.notComparable());
    }

    @Test
    @DisplayName("runtime-created entities produce COMPARABLE agreeing comparisons on all three gates - the CORE-2b zero-coverage gap is closed")
    void runtimeFlowsAreComparableAndAgree() {
        Tally start = tally();

        // requireVisible + requireUse, allowed: the tenant admin lists a visible workspace
        Tally before = tally();
        assertThat(rest.withBasicAuth("cov-ta-a", "pw")
                .getForEntity(url("/admin/apps/" + wsX + "/members"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertComparableAgreement(before, "tenant admin reads own-org workspace");

        // requireVisible, denied: a foreign org's workspace is invisible (404 probe guard)
        before = tally();
        assertThat(rest.withBasicAuth("cov-ta-a", "pw")
                .getForEntity(url("/admin/apps/" + wsZ + "/members"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertComparableAgreement(before, "tenant admin probes foreign-org workspace");

        // requireUse, allowed: the member reads the workspace they belong to
        before = tally();
        assertThat(rest.withBasicAuth("cov-member-x", "pw")
                .getForEntity(url("/admin/apps/" + wsX + "/members"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertComparableAgreement(before, "member reads own workspace");

        // requireManage, denied: a MEMBER inviting is visible-but-forbidden
        before = tally();
        assertThat(rest.withBasicAuth("cov-member-x", "pw")
                .postForEntity(url("/admin/apps/" + wsX + "/members"),
                        Map.of("account_id", memberId.toString(), "workspace_role", "MEMBER"),
                        String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertComparableAgreement(before, "member attempts manage");

        // requireManage, allowed THROUGH THE MEMBERSHIP GRANT ALONE: the workspace admin's
        // base role is VIEWER, so agreement here proves the membership dual-write specifically
        before = tally();
        assertThat(rest.withBasicAuth("cov-wsadmin", "pw")
                .postForEntity(url("/admin/apps/" + wsX + "/members"),
                        Map.of("account_id", inviteeId.toString(), "workspace_role", "MEMBER"),
                        String.class).getStatusCode())
                .isEqualTo(HttpStatus.CREATED);
        assertComparableAgreement(before, "workspace admin manages through membership grant");

        // the collapse, stated once for the whole test: zero NOT_COMPARABLE, zero DISAGREE
        Tally end = tally();
        assertThat(end.notComparable())
                .as("not-comparable never moved: every runtime flow was comparable")
                .isEqualTo(start.notComparable());
        assertThat(end.disagree())
                .as("zero disagreements across all flows")
                .isEqualTo(start.disagree());
        assertThat(end.agree()).isGreaterThanOrEqualTo(start.agree() + 4);
    }
}
