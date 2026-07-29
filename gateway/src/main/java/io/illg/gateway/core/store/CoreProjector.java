package io.illg.gateway.core.store;

import io.illg.gateway.core.scope.ScopeRef;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * The dual-write projector (CORE-3a): the runtime twin of V25. Every method writes the new
 * world's counterpart of an old-world row, at the identifier {@link Derivation} predicts, so
 * a row created today is INDISTINGUISHABLE from one the migration projected, and re-running
 * V25 over a dual-written world changes nothing.
 *
 * <p>WHY PLAIN JDBC, NOT THE JPA REPOSITORIES: the entity listener that drives this class
 * fires in the MIDDLE of a Hibernate flush (with app-assigned UUIDs the insert executes at
 * commit-time flush, which is also after Spring's beforeCommit synchronizations have already
 * run - there is no later same-transaction hook to defer to). Issuing repository saves there
 * would re-enter the flush; issuing plain JDBC statements on the transaction's own connection
 * is safe, keeps ordering exact (the counterpart insert runs immediately after the old-world
 * insert), and keeps every SQL statement portable between the H2 fast suite and Postgres.
 *
 * <p>TRANSACTIONAL RULING (confirmed): no method here opens its own transaction - the
 * {@link JdbcTemplate} resolves the CALLER's transactional connection, and a genuine core
 * failure (constraint violation, connectivity) fails the flush and rolls the old-world write
 * back with it. A failed creation is visible and recoverable; a silently unprojected one is
 * neither. The one carve-out mirrors V25's own honesty rules: shapes the projection DECLARES
 * unprojectable (an account referencing an organization that has no scope -
 * admin_accounts.org_id has no FK, so such rows can exist) are SKIPPED here exactly as V25
 * skips them, because mirroring the projection includes mirroring its refusals.
 *
 * <p>Every method is idempotent: the derived identifier is checked before writing, so the
 * entity listener firing twice, or V25 re-running over dual-written rows, changes nothing.
 */
@Component
public class CoreProjector {

    private final JdbcTemplate jdbc;

    public CoreProjector(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The platform root, created if absent - the V25 fixed id, so fresh H2 worlds self-seed. */
    public void ensureRoot(Instant at) {
        UUID rootId = Derivation.rootScopeId();
        Integer present = jdbc.queryForObject(
                "select count(*) from scopes where id = ? or kind = ?",
                Integer.class, rootId, ScopeRef.Kind.PLATFORM.name());
        if (present != null && present > 0) {
            return;
        }
        jdbc.update("insert into scopes (id, parent_id, kind, name, slug, path, depth, status, created_at, created_by) "
                        + "values (?, null, ?, 'Platform', 'platform', ?, 0, 'ACTIVE', ?, null)",
                rootId, ScopeRef.Kind.PLATFORM.name(), rootId.toString(), Timestamp.from(at));
    }

    public void projectOrganization(UUID orgId, String name, String status, Instant at) {
        ensureRoot(at);
        UUID scopeId = Derivation.orgScopeId(orgId);
        if (scopeExists(scopeId)) {
            return;
        }
        Map<String, Object> root = jdbc.queryForMap(
                "select id, path, depth from scopes where kind = ?", ScopeRef.Kind.PLATFORM.name());
        jdbc.update("insert into scopes (id, parent_id, kind, name, slug, path, depth, status, created_at, created_by) "
                        + "values (?, ?, ?, ?, ?, ?, ?, ?, ?, null)",
                scopeId, root.get("id"), ScopeRef.Kind.TENANT.name(), name,
                Derivation.slugFor(name, orgId), root.get("path") + "/" + scopeId,
                ((Number) root.get("depth")).intValue() + 1, status, Timestamp.from(at));
    }

    public void projectApp(UUID appId, UUID orgId, String name, String status, Instant at) {
        if (orgId == null) {
            return;   // V25's rule: an app with no organization projects to nothing
        }
        UUID scopeId = Derivation.appScopeId(appId);
        if (scopeExists(scopeId)) {
            return;
        }
        UUID tenantScope = Derivation.orgScopeId(orgId);
        if (!scopeExists(tenantScope)) {
            return;   // org itself unprojected (no FK guarantees it exists) - V25 skips too
        }
        Map<String, Object> tenant = jdbc.queryForMap(
                "select path, depth from scopes where id = ?", tenantScope);
        jdbc.update("insert into scopes (id, parent_id, kind, name, slug, path, depth, status, created_at, created_by) "
                        + "values (?, ?, ?, ?, ?, ?, ?, ?, ?, null)",
                scopeId, tenantScope, ScopeRef.Kind.GROUP.name(), name,
                Derivation.slugFor(name, appId), tenant.get("path") + "/" + scopeId,
                ((Number) tenant.get("depth")).intValue() + 1, status, Timestamp.from(at));
    }

    /** Principal (same id as the account) plus the grant its role implies, per V25's table. */
    public void projectAccount(UUID accountId, String username, String role, UUID orgId,
                               boolean enabled, Instant at) {
        UUID tenantScope = orgId == null ? null : Derivation.orgScopeId(orgId);
        if (tenantScope != null && !scopeExists(tenantScope)) {
            return;   // V25's rule: org-scoped account whose org has no scope is unprojectable
        }
        Integer principalPresent = jdbc.queryForObject(
                "select count(*) from principals where id = ?", Integer.class, accountId);
        if (principalPresent == null || principalPresent == 0) {
            jdbc.update("insert into principals (id, kind, tenant_id, display_name, email, status, created_at) "
                            + "values (?, 'HUMAN', ?, ?, null, ?, ?)",
                    accountId, tenantScope, username,
                    enabled ? "ACTIVE" : "SUSPENDED", Timestamp.from(at));
        }
        UUID grantId = Derivation.accountRoleGrantId(accountId);
        if (grantExists(grantId)) {
            return;
        }
        if ("ADMIN".equals(role) && orgId == null) {
            ensureRoot(at);
            insertGrant(grantId, accountId, Derivation.rootScopeId(), "OWNER", at);
        } else if ("TENANT_ADMIN".equals(role) && tenantScope != null) {
            insertGrant(grantId, accountId, tenantScope, "ADMIN", at);
        } else if ("VIEWER".equals(role) && tenantScope != null) {
            insertGrant(grantId, accountId, tenantScope, "VIEWER", at);
        }
        // any other shape (ADMIN with an org, scoped role without an org) is V25-unprojectable: skipped
    }

    /** Mirrors the only account mutation path at HEAD: the enabled toggle. */
    public void accountEnabledChanged(UUID accountId, boolean enabled, Instant at) {
        jdbc.update("update principals set status = ? where id = ?",
                enabled ? "ACTIVE" : "SUSPENDED", accountId);
    }

    public void projectMembership(UUID membershipId, UUID accountId, UUID workspaceId,
                                  String workspaceRole, Instant at) {
        UUID grantId = Derivation.membershipGrantId(membershipId);
        if (grantExists(grantId)) {
            return;
        }
        UUID scopeId = Derivation.appScopeId(workspaceId);
        Integer principalPresent = jdbc.queryForObject(
                "select count(*) from principals where id = ?", Integer.class, accountId);
        if (!scopeExists(scopeId) || principalPresent == null || principalPresent == 0) {
            return;   // V25's rule: a membership whose app or account is unprojected grants nothing
        }
        String role = "WORKSPACE_ADMIN".equals(workspaceRole) ? "ADMIN" : "DEVELOPER";
        insertGrant(grantId, accountId, scopeId, role, at);
    }

    /** A revoked membership revokes its grant - the mirror of the only removal path at HEAD. */
    public void membershipRemoved(UUID membershipId, Instant at) {
        jdbc.update("update grants set revoked_at = ? where id = ? and revoked_at is null",
                Timestamp.from(at), Derivation.membershipGrantId(membershipId));
    }

    private boolean scopeExists(UUID scopeId) {
        Integer count = jdbc.queryForObject(
                "select count(*) from scopes where id = ?", Integer.class, scopeId);
        return count != null && count > 0;
    }

    private boolean grantExists(UUID grantId) {
        Integer count = jdbc.queryForObject(
                "select count(*) from grants where id = ?", Integer.class, grantId);
        return count != null && count > 0;
    }

    private void insertGrant(UUID grantId, UUID principalId, UUID scopeId, String role, Instant at) {
        jdbc.update("insert into grants (id, principal_id, scope_id, role, source, expires_at, granted_by, created_at, revoked_at) "
                        + "values (?, ?, ?, ?, 'DIRECT', null, null, ?, null)",
                grantId, principalId, scopeId, role, Timestamp.from(at));
    }
}
