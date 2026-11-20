package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.identity.ApiKeyRepository;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * THE two-level security boundary (P1a's load-bearing suite), end-to-end over HTTP with the ruled
 * status-code split:
 *
 * <ul>
 *   <li><b>Cross-ORG</b> (path-scoped): TENANT_ADMIN of A on org-B paths → 403.</li>
 *   <li><b>Cross-anything id-probes</b>: a foreign workspace id 404s BYTE-IDENTICALLY (modulo the
 *       echoed id) to a nonexistent one — probing can never confirm existence. This covers both
 *       cross-org probes and the invitee-account oracle.</li>
 *   <li><b>Cross-WORKSPACE</b>: a WORKSPACE_ADMIN of X can manage X and only X — a same-org
 *       sibling workspace is visible (their org VIEWER baseline) but unmanageable → 403; a
 *       foreign-org workspace is invisible → 404.</li>
 *   <li><b>MEMBER never manages access</b> (the leak vector): invite/remove → 403, while their
 *       legitimate "use" powers (create keys, list) keep working.</li>
 *   <li><b>VIEWER is read-only</b> at the workspace level too: sees, never writes.</li>
 * </ul>
 *
 * Mutations proven able to turn this suite red (see the P1a mutation log): drop the org-scope
 * SpEL, short-circuit {@code WorkspaceScope.requireVisible}, admit MEMBER into
 * {@code requireManage}, admit same-org (VIEWER) into {@code requireUse}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class WorkspaceScopeSecurityTest {

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    AdminAccountRepository accounts;
    @Autowired
    OrganizationRepository orgs;
    @Autowired
    AppRepository apps;
    @Autowired
    ApiKeyRepository keys;
    @Autowired
    WorkspaceMembershipRepository memberships;
    @Autowired
    PasswordEncoder passwordEncoder;
    @Autowired
    dev.pointsman.gateway.tenancy.AdminAuditEventRepository audits;

    UUID orgA, orgB;          // two tenants
    UUID wsX, wsY;            // both under org A
    UUID wsZ;                 // under org B
    UUID memberAccountId;     // "member-x" — for membership bodies

    @BeforeEach
    void seedTwoOrgsThreeWorkspacesAndTheCast() {
        audits.deleteAll();
        memberships.deleteAll();
        keys.deleteAll();
        apps.deleteAll();
        orgs.deleteAll();
        accounts.deleteAll();

        orgA = orgs.save(new Organization("Org A")).getId();
        orgB = orgs.save(new Organization("Org B")).getId();
        wsX = apps.save(new App("ws-x", orgA)).getId();
        wsY = apps.save(new App("ws-y", orgA)).getId();
        wsZ = apps.save(new App("ws-z", orgB)).getId();

        String pw = passwordEncoder.encode("pw");
        accounts.save(new AdminAccount("root", pw, Role.ADMIN));
        accounts.save(new AdminAccount("ta-a", pw, Role.TENANT_ADMIN, orgA));
        accounts.save(new AdminAccount("ta-b", pw, Role.TENANT_ADMIN, orgB));
        accounts.save(new AdminAccount("viewer-a", pw, Role.VIEWER, orgA));
        // workspace humans: org-level baseline VIEWER(A), workspace power from the membership row
        AdminAccount wsAdminX = accounts.save(new AdminAccount("wsadmin-x", pw, Role.VIEWER, orgA));
        AdminAccount memberX = accounts.save(new AdminAccount("member-x", pw, Role.VIEWER, orgA));
        AdminAccount memberB = accounts.save(new AdminAccount("member-b", pw, Role.VIEWER, orgB));
        memberAccountId = memberX.getId();

        memberships.save(new WorkspaceMembership(wsAdminX.getId(), wsX, WorkspaceRole.WORKSPACE_ADMIN));
        memberships.save(new WorkspaceMembership(memberX.getId(), wsX, WorkspaceRole.MEMBER));
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private TestRestTemplate as(String username) {
        return rest.withBasicAuth(username, "pw");
    }

    private UUID freshAccount(String username, Role role, UUID orgId) {
        return accounts.save(new AdminAccount(username, passwordEncoder.encode("pw"), role, orgId)).getId();
    }

    // ── Cross-ORG (path-scoped → 403) ───────────────────────────────────────────

    @Test
    void tenantAdminCannotListOrCreateAnotherOrgsWorkspaces() {
        assertThat(as("ta-a").getForEntity(url("/admin/organizations/" + orgB + "/apps"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(as("ta-a").postForEntity(url("/admin/organizations/" + orgB + "/apps"),
                Map.of("name", "intruder"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        // and the happy path works, so the 403 above is the scope check, not a broken endpoint
        // (Slice 1a: the apps list is now the paginated page envelope — rows under "items")
        assertThat((List<?>) as("ta-a").getForEntity(url("/admin/organizations/" + orgA + "/apps"), Map.class)
                .getBody().get("items")).hasSize(2);
    }

    // ── Id-probes never confirm existence (404-as-missing) ─────────────────────

    @Test
    void aForeignOrgWorkspaceIs404IdenticalToANonexistentOne() {
        UUID ghost = UUID.randomUUID();
        ResponseEntity<String> foreign = as("ta-a").getForEntity(url("/admin/apps/" + wsZ), String.class);
        ResponseEntity<String> missing = as("ta-a").getForEntity(url("/admin/apps/" + ghost), String.class);

        assertThat(foreign.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        // byte-identical modulo the echoed id: substituting the probed id makes the bodies EQUAL,
        // so the response carries zero existence signal beyond the caller's own request
        assertThat(foreign.getBody().replace(wsZ.toString(), "ID"))
                .isEqualTo(missing.getBody().replace(ghost.toString(), "ID"));
    }

    @Test
    void invitingAForeignOrgAccountIs404IdenticalToAnUnknownAccount() {
        UUID foreignAccount = accounts.findByUsername("member-b").orElseThrow().getId();
        UUID ghostAccount = UUID.randomUUID();

        ResponseEntity<String> foreign = as("ta-a").postForEntity(url("/admin/apps/" + wsX + "/members"),
                Map.of("account_id", foreignAccount.toString(), "workspace_role", "MEMBER"), String.class);
        ResponseEntity<String> unknown = as("ta-a").postForEntity(url("/admin/apps/" + wsX + "/members"),
                Map.of("account_id", ghostAccount.toString(), "workspace_role", "MEMBER"), String.class);

        assertThat(foreign.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(foreign.getBody().replace(foreignAccount.toString(), "ID"))
                .as("a member-add must not be a cross-org account-id oracle")
                .isEqualTo(unknown.getBody().replace(ghostAccount.toString(), "ID"));
    }

    // ── Cross-WORKSPACE ─────────────────────────────────────────────────────────

    @Test
    void aWorkspaceAdminManagesTheirWorkspaceAndOnlyTheirs() {
        UUID invitee = freshAccount("invitee-1", Role.VIEWER, orgA);

        // their own workspace: full member management
        ResponseEntity<Map> added = as("wsadmin-x").postForEntity(url("/admin/apps/" + wsX + "/members"),
                Map.of("account_id", invitee.toString(), "workspace_role", "MEMBER"), Map.class);
        assertThat(added.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(as("wsadmin-x").exchange(url("/admin/apps/" + wsX + "/members/" + invitee),
                org.springframework.http.HttpMethod.DELETE, null, Void.class).getStatusCode())
                .isEqualTo(HttpStatus.NO_CONTENT);

        // the same-org SIBLING workspace: visible (org baseline) but NEVER manageable → 403
        assertThat(as("wsadmin-x").postForEntity(url("/admin/apps/" + wsY + "/members"),
                Map.of("account_id", invitee.toString(), "workspace_role", "MEMBER"), String.class)
                .getStatusCode())
                .as("WORKSPACE_ADMIN of X must not manage sibling workspace Y")
                .isEqualTo(HttpStatus.FORBIDDEN);

        // a FOREIGN-ORG workspace: invisible → 404-as-missing (no existence leak)
        assertThat(as("wsadmin-x").postForEntity(url("/admin/apps/" + wsZ + "/members"),
                Map.of("account_id", invitee.toString(), "workspace_role", "MEMBER"), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ── MEMBER: uses, never manages (the leak vector) ───────────────────────────

    @Test
    void aMemberCanUseTheWorkspaceButNeverManageItsMembers() {
        // use: create a key in their workspace
        ResponseEntity<Map> issued = as("member-x").postForEntity(url("/admin/apps/" + wsX + "/keys"),
                Map.of("label", "member-key", "kind", "service"), Map.class);
        assertThat(issued.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat((String) issued.getBody().get("key")).startsWith("pointsman_test_");

        // use: read the workspace + its keys + its member list
        assertThat(as("member-x").getForEntity(url("/admin/apps/" + wsX + "/keys"), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(as("member-x").getForEntity(url("/admin/apps/" + wsX + "/members"), List.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);

        // manage: NEVER — invite → 403, remove → 403 (plain members never invite)
        UUID invitee = freshAccount("invitee-2", Role.VIEWER, orgA);
        assertThat(as("member-x").postForEntity(url("/admin/apps/" + wsX + "/members"),
                Map.of("account_id", invitee.toString(), "workspace_role", "MEMBER"), String.class)
                .getStatusCode())
                .as("MEMBER inviting is the documented workspace-leak vector")
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(as("member-x").exchange(url("/admin/apps/" + wsX + "/members/" + memberAccountId),
                org.springframework.http.HttpMethod.DELETE, null, String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ── VIEWER: org-wide read-only, including workspaces ────────────────────────

    @Test
    void anOrgViewerSeesWorkspacesButEveryWriteIs403() {
        assertThat(as("viewer-a").getForEntity(url("/admin/apps/" + wsX), Map.class).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        assertThat(as("viewer-a").getForEntity(url("/admin/organizations/" + orgA + "/apps"), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(as("viewer-a").postForEntity(url("/admin/apps/" + wsX + "/keys"),
                Map.of("label", "nope"), String.class).getStatusCode())
                .as("VIEWER is read-only — key creation is a write")
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(as("viewer-a").postForEntity(url("/admin/organizations/" + orgA + "/apps"),
                Map.of("name", "nope"), String.class).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    // ── The org hierarchy above workspaces keeps working ────────────────────────

    @Test
    void tenantAdminAndGlobalAdminManageWorkspacesOfTheirScope() {
        UUID invitee = freshAccount("invitee-3", Role.VIEWER, orgA);
        assertThat(as("ta-a").postForEntity(url("/admin/apps/" + wsY + "/members"),
                Map.of("account_id", invitee.toString(), "workspace_role", "WORKSPACE_ADMIN"), Map.class)
                .getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(as("root").getForEntity(url("/admin/apps/" + wsZ), Map.class).getStatusCode())
                .as("global ADMIN sees every workspace")
                .isEqualTo(HttpStatus.OK);
        // a workspace-scoped key carries the full scope chain (app AND org)
        ResponseEntity<Map> issued = as("ta-a").postForEntity(url("/admin/apps/" + wsX + "/keys"),
                Map.of("label", "chain-check", "kind", "service"), Map.class);
        assertThat(issued.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        UUID keyId = UUID.fromString((String) issued.getBody().get("id"));
        assertThat(keys.findById(keyId).orElseThrow().getAppId()).isEqualTo(wsX);
        assertThat(keys.findById(keyId).orElseThrow().getOrgId()).isEqualTo(orgA);
    }
}
