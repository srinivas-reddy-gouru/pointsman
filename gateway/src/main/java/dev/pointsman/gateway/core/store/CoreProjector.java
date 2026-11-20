package dev.pointsman.gateway.core.store;

import dev.pointsman.gateway.core.scope.ScopeRef;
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

    // ── the limit dual-write: V31's runtime twin ────────────────────────────────

    /**
     * Project one level's limit columns into {@code limit_rules} - the runtime twin of V31,
     * exactly as {@link #projectOrganization} is V25's. Same deterministic identifiers
     * ({@link Derivation#limitRuleId}), same shapes, so a rule written here and one the
     * migration wrote for the same column are THE SAME ROW and re-running V31 over a
     * dual-written world changes nothing.
     *
     * <p><b>THE HAZARD THIS METHOD IS SHAPED AROUND: removing a limit removes its rule.</b>
     * A null-or-zero column means no limit; each kind therefore DELETES its rule first and
     * re-inserts only when a positive value stands. If a cleared limit's rule survived, the
     * limit would still apply after the flip and could not be removed - worse than never having
     * existed, the mirror of the projection's zero-budget hazard. Delete-then-insert is also
     * what keeps every statement portable between the H2 fast suite and Postgres (no
     * ON CONFLICT dialect), and idempotent.
     *
     * <p><b>CONCURRENCY WRITES NOTHING</b> - it does not project (a gauge, not a counter; V31
     * says why), so no method here reads a concurrency column.
     */
    public void projectOrganizationLimits(UUID orgId, Integer rpm, Integer tpm,
                                          java.math.BigDecimal budget, String budgetWindow) {
        projectLimitLevel("org", orgId, Derivation.orgScopeId(orgId),
                "{}", "[]", "SCOPE", rpm, tpm, budget, budgetWindow);
    }

    public void projectAppLimits(UUID appId, Integer rpm, Integer tpm,
                                 java.math.BigDecimal budget, String budgetWindow) {
        projectLimitLevel("app", appId, Derivation.appScopeId(appId),
                "{}", "[]", "SCOPE", rpm, tpm, budget, budgetWindow);
    }

    /** A user's rules attach at their org's scope (falling back app, then root - V31's chain),
     *  pinning and counting the principal. */
    public void projectUserLimits(UUID userId, UUID orgId, UUID appId, Integer rpm, Integer tpm,
                                  java.math.BigDecimal budget, String budgetWindow) {
        UUID scope = orgId != null ? Derivation.orgScopeId(orgId)
                : appId != null ? Derivation.appScopeId(appId)
                : Derivation.rootScopeId();
        projectLimitLevel("user", userId, scope,
                "{\"principal\":\"" + userId + "\"}", "[\"principal\"]", "PRINCIPAL",
                rpm, tpm, budget, budgetWindow);
    }

    /**
     * A KEY'S OWN LIMITS FOLLOW THE KEY, NOT ITS HOME. They attach at the key's DERIVED chain
     * mirror ({@link Derivation#credentialScopeId}: the app's group, else the org's tenant, else
     * the root), pinning and counting the credential. Keys carry no budget_window column - MONTHLY.
     *
     * <p>WHY THE MIRROR AND NOT THE STORED HOME. Where a key is homed decides which INHERITED
     * rules reach it; its own limit is a fact about the key and must reach it wherever the walk
     * comes from. Under the shipped default the walked path derives from the chain and never
     * visits an authored home, so a rule attached at a deep home was resolved by nothing: a
     * deep-homed key's own rate limit enforced NOWHERE while both read surfaces said it applied
     * (the four readings are in the findings file). The mirror is on the derived path by
     * definition, and it is on the STORED path because of what the key door ADMITS, not because
     * both paths happen to include it today: the org door requires a home inside the org's
     * subtree (so the tenant scope is an ancestor), and the app door requires a home inside the
     * app's group (so the app scope is). That admission rule is the reason this is a fix and not
     * a coincidence, and it is pinned beside this method's own pin.
     *
     * <p>V31 wrote pre-existing rows at {@code COALESCE(scope_id, derived)}; V26 had backfilled
     * scope_id AS the derivation, so every pre-existing row already sits where this writes. The
     * rows that did not - keys issued through the key door with an explicit deep home - are
     * re-homed by V45, one derivation in SQL, and there was exactly one in the development
     * database when this landed.
     */
    public void projectKeyLimits(UUID keyId, UUID appId, UUID orgId,
                                 Integer rpm, Integer tpm, java.math.BigDecimal budget) {
        UUID scope = Derivation.credentialScopeId(appId, orgId);
        projectLimitLevel("key", keyId, scope,
                "{\"credential\":\"" + keyId + "\"}", "[\"credential\"]", "CREDENTIAL",
                rpm, tpm, budget, null);
    }

    // ── allow-lists as policy_value rows (Arc D step 2: dual-write) ────────────────────────

    /**
     * One level's allow-list writes as its policy_value row alongside the column. INHERIT (or
     * an empty set) projects as ABSENCE - the row is deleted, because absence is "no opinion",
     * the composition identity; EXPLICIT upserts exactly V39's row: same deterministic id
     * ({@link Derivation#allowPolicyScopeRowId}), same sorted-compact spelling (shared with
     * {@link PolicyValueEntity#writeValue} - one function, not two spellings). The USER level
     * has NO projector here ON PURPOSE: the honest interim (V39's header) keeps users out of
     * the principals id space until the users projection lands.
     *
     * <p>Column names are quoted because KEY and VALUE are H2 reserved words and this JDBC
     * runs against both engines (H2 fast suite builds the table from the entity's quoted
     * columns; Postgres's unquoted DDL folds to the same lowercase names).
     */
    public void projectScopeAllow(UUID scopeId, java.util.List<String> allowedModels) {
        UUID id = Derivation.allowPolicyScopeRowId(scopeId);
        jdbc.update("delete from policy_value where id = ?", id);
        if (allowedModels == null || allowedModels.isEmpty() || !scopeExists(scopeId)) {
            return;
        }
        jdbc.update("insert into policy_value (id, scope_id, subject_kind, subject_id, "
                        + "\"key\", \"value\", created_at) "
                        + "values (?, ?, 'SCOPE', null, 'allowed_models', ?, now())",
                id, scopeId, PolicyValueEntity.writeValue(new java.util.TreeSet<>(allowedModels)));
    }

    /** A key's allow-list becomes a CREDENTIAL row at the key's DERIVED chain mirror - the same
     *  ruling as {@link #projectKeyLimits}, for the same reason: the row is about the key, and
     *  the shadow and the tree-side composition look for it along whichever path is walked. */
    public void projectKeyAllow(UUID keyId, UUID appId, UUID orgId,
                                java.util.List<String> allowedModels) {
        UUID id = Derivation.allowPolicyCredentialRowId(keyId);
        jdbc.update("delete from policy_value where id = ?", id);
        UUID scope = Derivation.credentialScopeId(appId, orgId);
        if (allowedModels == null || allowedModels.isEmpty() || !scopeExists(scope)) {
            return;
        }
        jdbc.update("insert into policy_value (id, scope_id, subject_kind, subject_id, "
                        + "\"key\", \"value\", created_at) "
                        + "values (?, ?, 'CREDENTIAL', ?, 'allowed_models', ?, now())",
                id, scope, keyId,
                PolicyValueEntity.writeValue(new java.util.TreeSet<>(allowedModels)));
    }

    /** A removed entity takes its projected allow-list with it. */
    public void removeScopeAllow(UUID scopeId) {
        jdbc.update("delete from policy_value where id = ?",
                Derivation.allowPolicyScopeRowId(scopeId));
    }

    public void removeKeyAllow(UUID keyId) {
        jdbc.update("delete from policy_value where id = ?",
                Derivation.allowPolicyCredentialRowId(keyId));
    }

    /** A removed entity takes its limit rules with it - no orphan governs deleted identity. */
    public void removeLimitRules(String level, UUID rowId) {
        for (String kind : new String[]{"rpm", "tpm", "budget"}) {
            jdbc.update("delete from limit_rules where id = ?",
                    Derivation.limitRuleId(level, kind, rowId));
        }
    }

    private void projectLimitLevel(String level, UUID rowId, UUID scopeId,
                                   String appliesWhen, String countBy, String actionAppliesTo,
                                   Integer rpm, Integer tpm, java.math.BigDecimal budget,
                                   String budgetWindow) {
        upsertRollingRule(Derivation.limitRuleId(level, "rpm", rowId), scopeId, appliesWhen,
                countBy, actionAppliesTo, "REQUESTS",
                rpm == null || rpm <= 0 ? null : java.math.BigDecimal.valueOf(rpm));
        upsertRollingRule(Derivation.limitRuleId(level, "tpm", rowId), scopeId, appliesWhen,
                countBy, actionAppliesTo, "TOKENS",
                tpm == null || tpm <= 0 ? null : java.math.BigDecimal.valueOf(tpm));
        upsertBudgetRule(Derivation.limitRuleId(level, "budget", rowId), scopeId, appliesWhen,
                countBy, actionAppliesTo,
                budget == null || budget.signum() <= 0 ? null : budget, budgetWindow);
    }

    /** Delete-then-insert: absent stays absent, present is exactly V31's row. */
    private void upsertRollingRule(UUID id, UUID scopeId, String appliesWhen, String countBy,
                                   String actionAppliesTo, String amount, java.math.BigDecimal value) {
        jdbc.update("delete from limit_rules where id = ?", id);
        if (value == null) {
            return;
        }
        jdbc.update("insert into limit_rules (id, scope_id, applies_when, count_by, amount, budget, "
                        + "window_kind, window_count, window_unit, anchor_zone, anchor_reset_time, "
                        + "anchor_day, action, action_applies_to, action_duration_seconds) "
                        + "values (?, ?, ?, ?, ?, ?, 'ROLLING', 1, 'MINUTE', null, null, null, "
                        + "'BLOCK', ?, null)",
                id, scopeId, appliesWhen, countBy, amount, value, actionAppliesTo);
    }

    private void upsertBudgetRule(UUID id, UUID scopeId, String appliesWhen, String countBy,
                                  String actionAppliesTo, java.math.BigDecimal value,
                                  String budgetWindow) {
        jdbc.update("delete from limit_rules where id = ?", id);
        if (value == null) {
            return;
        }
        String unit = "DAILY".equals(budgetWindow) ? "DAY"
                : "WEEKLY".equals(budgetWindow) ? "WEEK" : "MONTH";
        Integer day = "DAILY".equals(budgetWindow) ? null : 1;
        jdbc.update("insert into limit_rules (id, scope_id, applies_when, count_by, amount, budget, "
                        + "window_kind, window_count, window_unit, anchor_zone, anchor_reset_time, "
                        + "anchor_day, action, action_applies_to, action_duration_seconds) "
                        + "values (?, ?, ?, ?, 'COST', ?, 'CALENDAR', 1, ?, 'UTC', '00:00', ?, "
                        + "'BLOCK', ?, null)",
                id, scopeId, appliesWhen, countBy, value, unit, day, actionAppliesTo);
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
