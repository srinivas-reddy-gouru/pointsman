package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.core.store.CoreProjector;
import dev.pointsman.gateway.core.store.Derivation;
import dev.pointsman.gateway.identity.App;
import dev.pointsman.gateway.identity.AppRepository;
import dev.pointsman.gateway.identity.Organization;
import dev.pointsman.gateway.identity.OrganizationRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CORE-3a: the dual-write hook, observed from outside. Every write here goes through the OLD
 * world's repositories - the same door production code and 24 existing test classes use - and
 * every assertion reads the NEW world's tables with raw SQL at the identifier
 * {@link Derivation} predicts. Writes run in REAL committed transactions (a
 * {@link TransactionTemplate}, not the test-rollback wrapper) because the hook defers to
 * beforeCommit - a projection that only materialises on commit is invisible to a test that
 * never commits.
 *
 * <p>The V25 mapping table is asserted case by case, because each row of that table is a
 * hypothesis this hook must now uphold AT RUNTIME: TENANT_ADMIN -> ADMIN at the org scope,
 * global ADMIN -> OWNER at the root, VIEWER -> VIEWER, WORKSPACE_ADMIN -> ADMIN at the app
 * scope, MEMBER -> DEVELOPER. The V25-unprojectable shapes (an account whose org has no
 * scope, an app with no org) are pinned as SKIPPED-NOT-FAILED - mirroring the projection
 * includes mirroring its refusals, and admin_accounts.org_id has no FK so such rows are
 * legal in the old world.
 */
@DataJpaTest
@ActiveProfiles("test")
@Import({CoreProjector.class, CoreDualWriteListener.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CoreDualWriteTest {

    @Autowired OrganizationRepository orgs;
    @Autowired AppRepository apps;
    @Autowired AdminAccountRepository accounts;
    @Autowired WorkspaceMembershipRepository memberships;
    @Autowired DataSource dataSource;
    @Autowired PlatformTransactionManager txManager;

    JdbcTemplate jdbc;
    TransactionTemplate tx;

    @BeforeEach
    void setUp() {
        jdbc = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(txManager);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("delete from grants");
        jdbc.update("delete from principals");
        jdbc.update("delete from scopes");
        jdbc.update("delete from workspace_memberships");
        jdbc.update("delete from admin_accounts");
        jdbc.update("delete from apps");
        jdbc.update("delete from organizations");
    }

    private Map<String, Object> row(String table, UUID id) {
        return jdbc.queryForMap("select * from " + table + " where id = ?", id);
    }

    private int count(String table, UUID id) {
        return jdbc.queryForObject("select count(*) from " + table + " where id = ?", Integer.class, id);
    }

    @Test
    @DisplayName("creating an organization projects a TENANT scope under a self-seeded root, at the V25-derived id")
    void organizationCreationProjectsTenantScope() {
        UUID orgId = tx.execute(s -> orgs.save(new Organization("Apple Inc.")).getId());

        UUID rootId = Derivation.rootScopeId();
        Map<String, Object> root = row("scopes", rootId);
        assertThat(root.get("kind")).isEqualTo("PLATFORM");
        assertThat(root.get("path")).isEqualTo(rootId.toString());

        UUID scopeId = Derivation.orgScopeId(orgId);
        Map<String, Object> scope = row("scopes", scopeId);
        assertThat(scope.get("kind")).isEqualTo("TENANT");
        assertThat(scope.get("parent_id")).hasToString(rootId.toString());
        assertThat(scope.get("name")).isEqualTo("Apple Inc.");
        assertThat(scope.get("slug")).isEqualTo(Derivation.slugFor("Apple Inc.", orgId));
        assertThat(scope.get("path")).isEqualTo(rootId + "/" + scopeId);
        assertThat(scope.get("depth")).hasToString("1");
        assertThat(scope.get("status")).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("creating an app projects a GROUP scope under its organization's tenant scope")
    void appCreationProjectsGroupScope() {
        UUID orgId = tx.execute(s -> orgs.save(new Organization("Org")).getId());
        UUID appId = tx.execute(s -> apps.save(new App("Health App", orgId)).getId());

        UUID tenantScope = Derivation.orgScopeId(orgId);
        UUID scopeId = Derivation.appScopeId(appId);
        Map<String, Object> scope = row("scopes", scopeId);
        assertThat(scope.get("kind")).isEqualTo("GROUP");
        assertThat(scope.get("parent_id")).hasToString(tenantScope.toString());
        assertThat(scope.get("slug")).isEqualTo(Derivation.slugFor("Health App", appId));
        assertThat(scope.get("path"))
                .isEqualTo(Derivation.rootScopeId() + "/" + tenantScope + "/" + scopeId);
        assertThat(scope.get("depth")).hasToString("2");
    }

    @Test
    @DisplayName("a TENANT_ADMIN account projects a principal (same id) plus ADMIN at the org scope")
    void tenantAdminProjectsPrincipalAndAdminGrant() {
        UUID orgId = tx.execute(s -> orgs.save(new Organization("Org")).getId());
        UUID accountId = tx.execute(s ->
                accounts.save(new AdminAccount("sarah", "x", Role.TENANT_ADMIN, orgId)).getId());

        Map<String, Object> principal = row("principals", accountId);
        assertThat(principal.get("kind")).isEqualTo("HUMAN");
        assertThat(principal.get("tenant_id")).hasToString(Derivation.orgScopeId(orgId).toString());
        assertThat(principal.get("display_name")).isEqualTo("sarah");
        assertThat(principal.get("status")).isEqualTo("ACTIVE");

        Map<String, Object> grant = row("grants", Derivation.accountRoleGrantId(accountId));
        assertThat(grant.get("principal_id")).hasToString(accountId.toString());
        assertThat(grant.get("scope_id")).hasToString(Derivation.orgScopeId(orgId).toString());
        assertThat(grant.get("role")).isEqualTo("ADMIN");
        assertThat(grant.get("source")).isEqualTo("DIRECT");
    }

    @Test
    @DisplayName("a global ADMIN account projects OWNER at the platform root")
    void globalAdminProjectsOwnerAtRoot() {
        UUID accountId = tx.execute(s ->
                accounts.save(new AdminAccount("root-admin", "x", Role.ADMIN, null)).getId());

        Map<String, Object> principal = row("principals", accountId);
        assertThat(principal.get("tenant_id")).isNull();

        Map<String, Object> grant = row("grants", Derivation.accountRoleGrantId(accountId));
        assertThat(grant.get("scope_id")).hasToString(Derivation.rootScopeId().toString());
        assertThat(grant.get("role")).isEqualTo("OWNER");
    }

    @Test
    @DisplayName("a VIEWER account projects VIEWER at the org scope")
    void viewerProjectsViewerGrant() {
        UUID orgId = tx.execute(s -> orgs.save(new Organization("Org")).getId());
        UUID accountId = tx.execute(s ->
                accounts.save(new AdminAccount("meera", "x", Role.VIEWER, orgId)).getId());

        Map<String, Object> grant = row("grants", Derivation.accountRoleGrantId(accountId));
        assertThat(grant.get("scope_id")).hasToString(Derivation.orgScopeId(orgId).toString());
        assertThat(grant.get("role")).isEqualTo("VIEWER");
    }

    @Test
    @DisplayName("memberships project per V25's table: WORKSPACE_ADMIN -> ADMIN, MEMBER -> DEVELOPER at the app scope")
    void membershipProjectsGrantAtAppScope() {
        UUID orgId = tx.execute(s -> orgs.save(new Organization("Org")).getId());
        UUID appId = tx.execute(s -> apps.save(new App("ws", orgId)).getId());
        UUID adminAcct = tx.execute(s ->
                accounts.save(new AdminAccount("wsadmin", "x", Role.VIEWER, orgId)).getId());
        UUID memberAcct = tx.execute(s ->
                accounts.save(new AdminAccount("member", "x", Role.VIEWER, orgId)).getId());
        UUID adminMembership = tx.execute(s -> memberships.save(
                new WorkspaceMembership(adminAcct, appId, WorkspaceRole.WORKSPACE_ADMIN)).getId());
        UUID memberMembership = tx.execute(s -> memberships.save(
                new WorkspaceMembership(memberAcct, appId, WorkspaceRole.MEMBER)).getId());

        UUID appScope = Derivation.appScopeId(appId);
        Map<String, Object> adminGrant = row("grants", Derivation.membershipGrantId(adminMembership));
        assertThat(adminGrant.get("scope_id")).hasToString(appScope.toString());
        assertThat(adminGrant.get("role")).isEqualTo("ADMIN");
        assertThat(adminGrant.get("revoked_at")).isNull();

        Map<String, Object> memberGrant = row("grants", Derivation.membershipGrantId(memberMembership));
        assertThat(memberGrant.get("scope_id")).hasToString(appScope.toString());
        assertThat(memberGrant.get("role")).isEqualTo("DEVELOPER");
    }

    @Test
    @DisplayName("removing a membership revokes its grant - the mirror of the only deletion path at HEAD")
    void membershipRemovalRevokesGrant() {
        UUID orgId = tx.execute(s -> orgs.save(new Organization("Org")).getId());
        UUID appId = tx.execute(s -> apps.save(new App("ws", orgId)).getId());
        UUID acct = tx.execute(s ->
                accounts.save(new AdminAccount("leaver", "x", Role.VIEWER, orgId)).getId());
        UUID membershipId = tx.execute(s -> memberships.save(
                new WorkspaceMembership(acct, appId, WorkspaceRole.MEMBER)).getId());
        assertThat(row("grants", Derivation.membershipGrantId(membershipId)).get("revoked_at")).isNull();

        tx.executeWithoutResult(s -> memberships.deleteById(membershipId));

        assertThat(row("grants", Derivation.membershipGrantId(membershipId)).get("revoked_at"))
                .isNotNull();
    }

    @Test
    @DisplayName("the enabled toggle - the only account mutation at HEAD - moves the principal between ACTIVE and SUSPENDED")
    void enabledToggleSyncsPrincipalStatus() {
        UUID orgId = tx.execute(s -> orgs.save(new Organization("Org")).getId());
        UUID accountId = tx.execute(s ->
                accounts.save(new AdminAccount("flick", "x", Role.VIEWER, orgId)).getId());
        assertThat(row("principals", accountId).get("status")).isEqualTo("ACTIVE");

        tx.executeWithoutResult(s -> {
            AdminAccount account = accounts.findById(accountId).orElseThrow();
            account.setEnabled(false);
            accounts.save(account);
        });
        assertThat(row("principals", accountId).get("status")).isEqualTo("SUSPENDED");

        tx.executeWithoutResult(s -> {
            AdminAccount account = accounts.findById(accountId).orElseThrow();
            account.setEnabled(true);
            accounts.save(account);
        });
        assertThat(row("principals", accountId).get("status")).isEqualTo("ACTIVE");
    }

    @Test
    @DisplayName("V25-unprojectable shapes are skipped, never failed: the old write commits and no counterpart appears")
    void unprojectableShapesAreSkippedNotFailed() {
        // an account whose org_id points at nothing - legal old-world data, org_id has no FK
        UUID phantomOrg = UUID.randomUUID();
        UUID accountId = tx.execute(s ->
                accounts.save(new AdminAccount("orphan", "x", Role.TENANT_ADMIN, phantomOrg)).getId());
        assertThat(count("admin_accounts", accountId)).isEqualTo(1);
        assertThat(count("principals", accountId)).isZero();
        assertThat(count("grants", Derivation.accountRoleGrantId(accountId))).isZero();

        // an app with no organization projects to nothing, exactly as V25 skips it
        UUID appId = tx.execute(s -> apps.save(new App("standalone", null)).getId());
        assertThat(count("apps", appId)).isEqualTo(1);
        assertThat(count("scopes", Derivation.appScopeId(appId))).isZero();
    }
}
