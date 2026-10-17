package dev.pointsman.gateway.identity;

import dev.pointsman.gateway.retention.RetentionService;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import dev.pointsman.gateway.tenancy.AdminException;
import dev.pointsman.gateway.tenancy.BudgetReset;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import dev.pointsman.gateway.tenancy.UsageEventRepository;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Control-plane CRUD for the four-level identity hierarchy ({@code organizations â apps â users â
 * api_keys}). It enforces <b>D3 chain integrity at write time</b>: the parent chain is validated and then
 * <b>copied onto the row</b>, so {@link IdentityResolver} can do its flat, join-free fetch on the auth hot
 * path (authoritative-on-key) and never has to re-derive the chain. A contradictory spec â e.g. a key
 * whose {@code org_id} â  its user's {@code org_id} â is rejected here, never persisted to drift.
 *
 * <h2>Cache invalidation â every mutating path, after commit</h2>
 * Every mutation of an existing row ends by invalidating the affected cached bundles everywhere: a key
 * mutation invalidates its one hash; a parent mutation (org/app/user status or limits) <b>fans out</b> to
 * every key beneath the parent, enumerated by the D3-denormalized {@code org_id/app_id/user_id} columns
 * ({@link ApiKeyRepository#findKeyHashesByOrgId} et al). The invalidation fires {@code afterCommit}, never
 * inside the transaction â invalidating early lets a racing resolver re-read the <em>old</em> row after
 * the eviction and re-cache it stale for a full TTL; after commit any re-read sees the new truth (and a
 * rollback correctly invalidates nothing). Creates don't invalidate: no bundle can be cached under a
 * brand-new random hash, and a new child never changes an existing key's bundle. With Redis disabled
 * (single-instance dev) the invalidator bean is absent and staleness falls back to the resolver's TTL.
 *
 * <p>The only identity control plane since the cutover (the legacy Tenant/VirtualKey {@code AdminService}
 * was deleted; control-plane <em>accounts</em> live in {@code AdminAccountService}).
 */
@Service
public class IdentityAdminService {

    private final OrganizationRepository organizations;
    private final AppRepository apps;
    private final UserRepository users;
    private final ApiKeyRepository apiKeys;
    private final ApiKeyFactory keyFactory;
    private final UsageEventRepository usageEvents;
    private final AdminAuditor auditor;
    private final IdentityInvalidator invalidator;   // null when pointsman.redis.enabled=false (Redis-off)
    private final IdentityResolver resolver;         // local L1 evict â works with or without Redis
    private final dev.pointsman.gateway.registry.ModelRegistry modelRegistry;   // dangling-name warnings (REQ-S2-11)
    private final EffectiveAllowSetCalculator allowSetCalculator;         // shadowed-grant preview (one-function rule)
    private final LimitClamp limitClamp;                                  // Slice 2a: the restrict-only write clamp + effective read
    private final LimitWriteGuard limitWriteGuard;   // refuses limit writes the disabled store could never enforce
    private final dev.pointsman.gateway.core.store.CoreProjector ruleWriter;    // the columns are gone: limits WRITE AS RULES, nothing else
    private final dev.pointsman.gateway.core.store.LimitRuleSnapshot ruleSnapshot;
    private final dev.pointsman.gateway.core.store.PolicyValueSnapshot policySnapshot;
    private final dev.pointsman.gateway.core.store.LimitRuleRepository limitRules;
    private final RetentionService retention;                             // Retention-b: the ceiling's ONE owner
    private final dev.pointsman.gateway.tenancy.AdminAccountRepository adminAccounts;   // V34: classify-to-personal names a REAL account

    public IdentityAdminService(OrganizationRepository organizations, AppRepository apps,
                                UserRepository users, ApiKeyRepository apiKeys, ApiKeyFactory keyFactory,
                                UsageEventRepository usageEvents, AdminAuditor auditor,
                                Optional<IdentityInvalidator> invalidator,
                                IdentityResolver resolver,
                                dev.pointsman.gateway.registry.ModelRegistry modelRegistry,
                                EffectiveAllowSetCalculator allowSetCalculator,
                                LimitClamp limitClamp,
                                RetentionService retention,
                                dev.pointsman.gateway.core.store.CoreProjector ruleWriter,
                                dev.pointsman.gateway.core.store.LimitRuleSnapshot ruleSnapshot,
                                dev.pointsman.gateway.core.store.PolicyValueSnapshot policySnapshot,
                                dev.pointsman.gateway.core.store.LimitRuleRepository limitRules,
                                dev.pointsman.gateway.tenancy.AdminAccountRepository adminAccounts,
                                LimitWriteGuard limitWriteGuard,
                                dev.pointsman.gateway.core.store.CoreStore coreStore) {
        this.organizations = organizations;
        this.limitWriteGuard = limitWriteGuard;
        this.coreStore = coreStore;
        this.apps = apps;
        this.users = users;
        this.apiKeys = apiKeys;
        this.keyFactory = keyFactory;
        this.usageEvents = usageEvents;
        this.auditor = auditor;
        this.invalidator = invalidator.orElse(null);
        this.resolver = resolver;
        this.modelRegistry = modelRegistry;
        this.allowSetCalculator = allowSetCalculator;
        this.limitClamp = limitClamp;
        this.retention = retention;
        this.ruleWriter = ruleWriter;
        this.ruleSnapshot = ruleSnapshot;
        this.policySnapshot = policySnapshot;
        this.limitRules = limitRules;
        this.adminAccounts = adminAccounts;
    }

    // ── the rule write path (the columns are gone) ────────────────────────────────
    // A limit set through the admin surface produces a RULE and nothing else: the same writer
    // the dual-write used, now called directly with the requested values, and the engine's
    // snapshot swaps after the transaction commits (rollback swaps nothing).

    /** The allow-policy twin of reloadRulesAfterCommit: the shadow reads the policy snapshot,
     *  and a committed allow-list write must swap it - rollback swaps nothing. Null-tolerant
     *  for manually-constructed test slices that predate the snapshot. */
    /** M-1: the control-plane change seam - bumps the version, reloads all four snapshots locally
     *  after commit, publishes control.changed. Setter-injected so the hand-built fixtures keep
     *  compiling; when absent the two hooks below fall back to their pre-M-1 local reload. */
    private dev.pointsman.gateway.control.ControlPlaneChange controlChange;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setControlChange(dev.pointsman.gateway.control.ControlPlaneChange controlChange) {
        this.controlChange = controlChange;
    }

    private void reloadPolicyAfterCommit() {
        if (controlChange != null) {
            controlChange.changed();   // M-1: every instance, not this one
            return;
        }
        if (policySnapshot == null) {
            return;
        }
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            policySnapshot.reload();
                        }
                    });
        } else {
            policySnapshot.reload();
        }
    }

    private void reloadRulesAfterCommit() {
        if (controlChange != null) {
            controlChange.changed();   // M-1: every instance, not this one
            return;
        }
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            ruleSnapshot.reload();
                        }
                    });
        } else {
            ruleSnapshot.reload();
        }
    }

    /** The stored window of a level's existing budget rule (updates PRESERVE it - V21: the four
     *  PUTs reject a window, so an update must not silently move a reset). Null = no rule yet,
     *  and the writer applies its documented MONTHLY default. */
    private BudgetReset currentWindowOf(String level, UUID rowId) {
        return limitRules.findById(dev.pointsman.gateway.core.store.Derivation.limitRuleId(level, "budget", rowId))
                .map(e -> e.toDomain().window().unit())
                .map(u -> switch (u) {
                    case DAY -> BudgetReset.DAILY;
                    case WEEK -> BudgetReset.WEEKLY;
                    default -> BudgetReset.MONTHLY;
                })
                .orElse(null);
    }

    private static String windowName(BudgetReset window) {
        return window == null ? null : window.name();
    }

    /** A rotation is a NEW SECRET for the SAME contract: the old key's limit RULES copy to the
     *  fresh key exactly as its allow-list and policy fields do. */
    private void copyKeyLimitRules(ApiKey old, ApiKey fresh) {
        Integer rpm = ruleBudgetOf("key", "rpm", old.getId());
        Integer tpm = ruleBudgetOf("key", "tpm", old.getId());
        java.math.BigDecimal budget = limitRules
                .findById(dev.pointsman.gateway.core.store.Derivation.limitRuleId("key", "budget", old.getId()))
                .map(e -> e.toDomain().budget()).orElse(null);
        ruleWriter.projectKeyLimits(fresh.getId(), fresh.getAppId(),
                fresh.getOrgId(), rpm, tpm, budget);
        // the rotated key inherits the old key's allow-list; its policy row follows it
        ruleWriter.projectKeyAllow(fresh.getId(), fresh.getAppId(),
                fresh.getOrgId(), fresh.getAllowedModels());
        reloadPolicyAfterCommit();
    }

    private java.math.BigDecimal ruleDecimalOf(String level, String kind, UUID rowId) {
        return limitRules.findById(dev.pointsman.gateway.core.store.Derivation.limitRuleId(level, kind, rowId))
                .map(e -> e.toDomain().budget()).orElse(null);
    }

    private Integer ruleBudgetOf(String level, String kind, UUID rowId) {
        return limitRules.findById(dev.pointsman.gateway.core.store.Derivation.limitRuleId(level, kind, rowId))
                .map(e -> e.toDomain().budget().intValue()).orElse(null);
    }

    /** Per-level limits for a create call ({@code null} field = no limit at that level). */
    public record LimitSpec(Integer rpm, Integer tpm, BigDecimal budget, Integer concurrency,
                            BudgetReset budgetWindow) {
        public static final LimitSpec NONE = new LimitSpec(null, null, null, null, null);
    }

    /**
     * Everything needed to mint a key. Which parent id is set implies the key's shape (user- / app- / org-
     * level, or fully standalone when all are null); {@link #issueKey} validates + fills in the rest of the
     * chain. {@code label} is operator-facing display metadata; {@code overrides} are optional per-key
     * limits; {@code allowedModels} is the allow-list.
     */
    public record KeySpec(String label, UUID userId, UUID appId, UUID orgId, LimitSpec overrides,
                          List<String> allowedModels, Instant expiresAt, String defaultModel,
                          KeyKind kind, UUID ownerAccountId, UUID scopeId) {

        /** Back-compat arity (the IdentityBundle precedent): every pre-scope caller keeps its
         *  shape, and an absent scope means the derived chain mirror, exactly as before. */
        public KeySpec(String label, UUID userId, UUID appId, UUID orgId, LimitSpec overrides,
                       List<String> allowedModels, Instant expiresAt, String defaultModel,
                       KeyKind kind, UUID ownerAccountId) {
            this(label, userId, appId, orgId, overrides, allowedModels, expiresAt, defaultModel,
                    kind, ownerAccountId, null);
        }

        /** V34: kind is REQUIRED with no default, so there is no convenience arity without it.
         *  {@code ownerAccountId} is the SESSION's account for PERSONAL keys (captured by the
         *  door, never accepted from a request body) and null otherwise. */
        public KeySpec(String label, UUID userId, UUID appId, UUID orgId, LimitSpec overrides,
                       List<String> allowedModels, Instant expiresAt, KeyKind kind, UUID ownerAccountId) {
            this(label, userId, appId, orgId, overrides, allowedModels, expiresAt, null, kind, ownerAccountId);
        }
    }

    /** A freshly issued key: the raw secret to show <b>once</b> + the persisted row. */
    public record IssuedKey(String rawKey, ApiKey key) {
    }

    // ââ organizations ââââââââââââââââââââââââââââââââââââââââââââââââââââââââââ

    @Transactional
    public Organization createOrganization(String name, LimitSpec limits) {
        Organization org = new Organization(name);
        LimitSpec l = orNone(limits);
        limitWriteGuard.requireStoreToWrite(l);
        limitClamp.clamp("organization", l, null, null, null);   // org's only ceiling is the engine global
        org.setConcurrencyLimit(l.concurrency());
        Organization saved = organizations.save(org);
        ruleWriter.projectOrganizationLimits(saved.getId(), l.rpm(), l.tpm(), l.budget(),
                windowName(l.budgetWindow()));
        reloadRulesAfterCommit();
        auditor.record("org.create", "ORGANIZATION", saved.getId(), detail("name", name));
        return saved;
    }

    /** All organizations (the admin listing). */
    @Transactional(readOnly = true)
    public List<Organization> listOrganizations() {
        return organizations.findAll();
    }

    /** An org's workspaces (apps). Org-scope authorisation happens at the REST layer. */
    @Transactional(readOnly = true)
    public List<App> listApps(UUID orgId) {
        requireOrg(orgId);
        return apps.findByOrgId(orgId);
    }

    // ── Slice 1a: the scale-ready paginated reads (search + whitelisted sort ride the Pageable) ──

    /** One org by id, or 404 (the breadcrumb name lookup). Org-scope authz is at the REST layer. */
    @Transactional(readOnly = true)
    public Organization getOrganization(UUID orgId) {
        return requireOrg(orgId);
    }

    /** The tenant roster — paginated + name-searched (ADMIN only, the one unscoped list). */
    @Transactional(readOnly = true)
    public Page<Organization> pageOrganizations(String search, Pageable pageable) {
        return organizations.search(searchTerm(search), pageable);
    }

    /** Apps under one org — paginated + searched. 404 for an unknown org (before any read). */
    @Transactional(readOnly = true)
    public Page<App> pageApps(UUID orgId, String search, Pageable pageable) {
        requireOrg(orgId);
        return apps.pageByOrgId(orgId, searchTerm(search), pageable);
    }

    /** Keys under one org — paginated + searched (prefix/label). 404 for an unknown org. */
    @Transactional(readOnly = true)
    public Page<ApiKey> pageKeysByOrg(UUID orgId, String search, Pageable pageable) {
        requireOrg(orgId);
        return apiKeys.pageByOrgId(orgId, searchTerm(search), pageable);
    }

    public record KeyInventory(Page<ApiKey> page, long unclassified) { }

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public KeyInventory browseKeys(UUID orgId, int page, int size, String search, boolean unclassified) {
        requireOrg(orgId);
        var request = dev.pointsman.gateway.api.admin.AdminPaging.browse(page, size, search,
                org.springframework.data.domain.Sort.by(org.springframework.data.domain.Sort.Direction.DESC, "createdAt", "id"));
        return new KeyInventory(apiKeys.browseByOrg(orgId, search.strip().toLowerCase(java.util.Locale.ROOT), unclassified, request),
                apiKeys.countByOrgIdAndKind(orgId, KeyKind.UNCLASSIFIED));
    }

    /** An app's STANDALONE (user-less) keys — paginated + searched. Slice 1b: attributed keys have
     *  their one home under their user, so the app-keys leaf shows only {@code user_id IS NULL} keys
     *  (the "Standalone keys" affordance). App visibility is checked at the REST layer
     *  (WorkspaceScope.requireVisible → 404-as-missing) before this runs. */
    @Transactional(readOnly = true)
    public Page<ApiKey> pageStandaloneKeysByApp(UUID appId, String search, Pageable pageable) {
        return apiKeys.pageStandaloneByAppId(appId, searchTerm(search), pageable);
    }

    /** Batched apps-count for the roster page's orgs — one grouped scan, never per-row. */
    @Transactional(readOnly = true)
    public Map<UUID, Long> appCountsByOrg(java.util.Collection<UUID> orgIds) {
        return groupCounts(apps.countByOrgIdIn(orgIds));
    }

    /** Batched keys-count grouped by org — the roster's Keys column. */
    @Transactional(readOnly = true)
    public Map<UUID, Long> keyCountsByOrg(java.util.Collection<UUID> orgIds) {
        return groupCounts(apiKeys.countByOrgIdIn(orgIds));
    }

    /** Batched keys-count grouped by app — the apps list's Keys column. */
    @Transactional(readOnly = true)
    public Map<UUID, Long> keyCountsByApp(java.util.Collection<UUID> appIds) {
        return groupCounts(apiKeys.countByAppIdIn(appIds));
    }

    // ── Slice 1b: the Users tier (app-scoped + org-direct), paginated ──

    /** Users under one app — paginated + email-searched. App visibility is checked at the REST
     *  layer (WorkspaceScope.requireVisible → 404-as-missing) before this runs. */
    @Transactional(readOnly = true)
    public Page<User> pageUsersByApp(UUID appId, String search, Pageable pageable) {
        return users.pageByAppId(appId, searchTerm(search), pageable);
    }

    /** Users under one org — app-scoped AND org-direct. 404 for an unknown org (before any read). */
    @Transactional(readOnly = true)
    public Page<User> pageUsersByOrg(UUID orgId, String search, Pageable pageable) {
        requireOrg(orgId);
        return users.pageByOrgId(orgId, searchTerm(search), pageable);
    }

    /** One user by id, or 404 (the breadcrumb lookup + the keys-leaf scope resolution). */
    @Transactional(readOnly = true)
    public User getUser(UUID userId) {
        return requireUser(userId);
    }

    /** Keys attributed to one user — paginated + searched. The user's visibility is checked at the
     *  REST layer (requireUser → requireVisible(user.appId) / org SpEL) before this runs. */
    @Transactional(readOnly = true)
    public Page<ApiKey> pageKeysByUser(UUID userId, String search, Pageable pageable) {
        return apiKeys.pageByUserId(userId, searchTerm(search), pageable);
    }

    /** Batched keys-count grouped by user — the users list's Keys column. */
    @Transactional(readOnly = true)
    public Map<UUID, Long> keyCountsByUser(java.util.Collection<UUID> userIds) {
        return groupCounts(apiKeys.countByUserIdIn(userIds));
    }

    /** Batched users-count grouped by app — the apps list's live Users column (1a's placeholder). */
    @Transactional(readOnly = true)
    public Map<UUID, Long> userCountsByApp(java.util.Collection<UUID> appIds) {
        return groupCounts(users.countByAppIdIn(appIds));
    }

    /** Batched users-count grouped by org — the org roster's live Users column. */
    @Transactional(readOnly = true)
    public Map<UUID, Long> userCountsByOrg(java.util.Collection<UUID> orgIds) {
        return groupCounts(users.countByOrgIdIn(orgIds));
    }

    /** Never bind null into a LIKE (Postgres infers bytea → lower(bytea) fails); "" matches all. */
    private static String searchTerm(String search) {
        return search == null ? "" : search.trim();
    }

    private static Map<UUID, Long> groupCounts(List<Object[]> rows) {
        Map<UUID, Long> out = new java.util.HashMap<>();
        for (Object[] row : rows) {
            out.put((UUID) row[0], ((Number) row[1]).longValue());
        }
        return out;
    }

    /**
     * Spend vs. budget for an org in the current calendar month (UTC) â a <b>reporting</b> sum over the
     * usage ledger, deliberately calendar-aligned like the legacy summary. It makes no enforcement claim:
     * the budget cap itself is enforced over the engine's configured tumbling window.
     */
    @Transactional(readOnly = true)
    public UsageSummary usageSummary(UUID orgId) {
        Organization org = requireOrg(orgId);
        Instant monthStart = YearMonth.now(ZoneOffset.UTC).atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC);
        BigDecimal spent = usageEvents.sumCostByOrgIdSinceForAdmin(orgId, monthStart);
        return new UsageSummary(orgId, org.getName(), spent, ruleDecimalOf("org", "budget", orgId),
                YearMonth.now(ZoneOffset.UTC).toString());   // e.g. "2026-07"
    }

    /** Calendar-month spend vs. budget for one org (see {@link #usageSummary}). */
    public record UsageSummary(UUID orgId, String orgName, BigDecimal spentUsd, BigDecimal limitUsd,
                               String period) {
    }

    /** Suspends an org: every key beneath it resolves inactive once the fan-out lands. Idempotent. */
    @Transactional
    public void suspendOrganization(UUID orgId) {
        setOrgStatus(orgId, AccountStatus.SUSPENDED);
    }

    /** Reactivates a suspended org: its keys resolve active again once the fan-out lands. Idempotent. */
    @Transactional
    public void reactivateOrganization(UUID orgId) {
        setOrgStatus(orgId, AccountStatus.ACTIVE);
    }

    /** Replaces the org's limits with {@code limits} ({@code null} field = no limit); fans out. */
    @Transactional
    public Organization updateOrganizationLimits(UUID orgId, LimitSpec limits) {
        Organization org = requireOrg(orgId);
        LimitSpec l = orNone(limits);
        rejectPerLevelWindow(l);                                  // V21: reserved, never written
        limitWriteGuard.requireStoreToWrite(l);
        limitClamp.clamp("organization", l, null, null, null);   // ceiling: engine global only
        org.setConcurrencyLimit(l.concurrency());
        ruleWriter.projectOrganizationLimits(orgId, l.rpm(), l.tpm(), l.budget(),
                windowName(currentWindowOf("org", orgId)));
        reloadRulesAfterCommit();
        organizations.save(org);
        invalidateAfterCommit(apiKeys.findKeyHashesByOrgId(orgId));
        auditor.record("org.update_limits", "ORGANIZATION", orgId, limitsDetail(l));
        return org;
    }

    /**
     * Retention-a: sets the org's operational-data retention ({@code null} = gateway default, 365).
     * Floor {@value dev.pointsman.gateway.retention.RetentionService#TENANT_FLOOR_DAYS} days — REJECTED below,
     * never clamped (the V21 rule: a clamped write is a lying write; configured must equal effective).
     * No key-hash fan-out: retention is read by the nightly job, never on the request path.
     */
    @Transactional
    public Organization updateOrganizationRetention(UUID orgId, Integer retentionDays) {
        Organization org = requireOrg(orgId);
        if (retentionDays != null && retentionDays < RetentionService.TENANT_FLOOR_DAYS) {
            throw new AdminException(HttpStatus.BAD_REQUEST, "invalid_request_error",
                    "retention_days " + retentionDays + " is below the " + RetentionService.TENANT_FLOOR_DAYS
                            + "-day floor (the longest dashboard read window); omit or null for the gateway default");
        }
        // Retention-b: the CEILING, reject-not-clamp like the floor. Lengthening is loosening —
        // more tenant data on the operator's storage (budget_rollup is per-entity-per-DAY, so
        // retention is the only bound on its window count). One owner for the value: the
        // retention service's knob, never a second @Value read that could drift.
        if (retentionDays != null && retentionDays > retention.tenantMaxDays()) {
            throw new AdminException(HttpStatus.BAD_REQUEST, "invalid_request_error",
                    "retention_days " + retentionDays + " is above the " + retention.tenantMaxDays()
                            + "-day ceiling; retention must be between " + RetentionService.TENANT_FLOOR_DAYS
                            + " and " + retention.tenantMaxDays() + " days (or null for the gateway default)");
        }
        org.setRetentionDays(retentionDays);
        organizations.save(org);
        auditor.record("org.update_retention", "ORGANIZATION", orgId,
                detail("retention_days", retentionDays == null ? "default" : String.valueOf(retentionDays)));
        return org;
    }

    private void setOrgStatus(UUID orgId, AccountStatus target) {
        Organization org = requireOrg(orgId);
        if (org.getStatus() == target) {
            return;   // idempotent â nothing changed, nothing to invalidate
        }
        org.setStatus(target);
        organizations.save(org);
        invalidateAfterCommit(apiKeys.findKeyHashesByOrgId(orgId));
        auditor.record(target == AccountStatus.SUSPENDED ? "org.suspend" : "org.reactivate",
                "ORGANIZATION", orgId, detail("name", org.getName()));
    }

    // ââ apps âââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââ

    @Transactional
    public App createApp(UUID orgId, String name, LimitSpec limits) {
        requireOrg(orgId);
        App app = new App(name, orgId);
        LimitSpec l = orNone(limits);
        limitWriteGuard.requireStoreToWrite(l);
        limitClamp.clamp("app", l, null, null, orgId);           // ceiling: org → global
        app.setConcurrencyLimit(l.concurrency());
        App saved = apps.save(app);
        ruleWriter.projectAppLimits(saved.getId(), l.rpm(), l.tpm(), l.budget(),
                windowName(l.budgetWindow()));
        reloadRulesAfterCommit();
        auditor.record("app.create", "APP", saved.getId(), detail("name", name, "org_id", str(orgId)));
        return saved;
    }

    /** Suspends an app: every key beneath it resolves inactive once the fan-out lands. Idempotent. */
    @Transactional
    public void suspendApp(UUID appId) {
        setAppStatus(appId, AccountStatus.SUSPENDED);
    }

    /** Reactivates a suspended app: its keys resolve active again once the fan-out lands. Idempotent. */
    @Transactional
    public void reactivateApp(UUID appId) {
        setAppStatus(appId, AccountStatus.ACTIVE);
    }

    /** Replaces the app's limits with {@code limits} ({@code null} field = no limit); fans out. */
    @Transactional
    public App updateAppLimits(UUID appId, LimitSpec limits) {
        App app = requireApp(appId);
        LimitSpec l = orNone(limits);
        rejectPerLevelWindow(l);                                  // V21: reserved, never written
        limitWriteGuard.requireStoreToWrite(l);
        limitClamp.clamp("app " + app.getName(), l, null, null, app.getOrgId());   // ceiling: org → global
        app.setConcurrencyLimit(l.concurrency());
        ruleWriter.projectAppLimits(appId, l.rpm(), l.tpm(), l.budget(),
                windowName(currentWindowOf("app", appId)));
        reloadRulesAfterCommit();
        apps.save(app);
        invalidateAfterCommit(apiKeys.findKeyHashesByAppId(appId));
        auditor.record("app.update_limits", "APP", appId, limitsDetail(l));
        return app;
    }

    private void setAppStatus(UUID appId, AccountStatus target) {
        App app = requireApp(appId);
        if (app.getStatus() == target) {
            return;   // idempotent
        }
        app.setStatus(target);
        apps.save(app);
        invalidateAfterCommit(apiKeys.findKeyHashesByAppId(appId));
        auditor.record(target == AccountStatus.SUSPENDED ? "app.suspend" : "app.reactivate",
                "APP", appId, detail("name", app.getName()));
    }

    // ââ users ââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââ

    @Transactional
    public User createUser(UUID orgId, UUID appId, String email, LimitSpec limits) {
        // D3: an app-scoped user's org is authoritatively the app's org; reject a contradicting orgId.
        if (appId != null) {
            App app = requireApp(appId);
            if (orgId != null && !orgId.equals(app.getOrgId())) {
                throw chainViolation("user org_id " + orgId + " â  app " + appId + "'s org_id " + app.getOrgId());
            }
            orgId = app.getOrgId();
        } else if (orgId != null) {
            requireOrg(orgId);
        }
        User user = new User(email, orgId, appId);
        LimitSpec l = orNone(limits);
        limitWriteGuard.requireStoreToWrite(l);
        limitClamp.clamp("user", l, null, appId, orgId);         // ceiling: app? → org → global (chain resolved above)
        user.setConcurrencyLimit(l.concurrency());
        User saved = users.save(user);
        ruleWriter.projectUserLimits(saved.getId(), orgId, appId, l.rpm(), l.tpm(), l.budget(),
                windowName(l.budgetWindow()));
        reloadRulesAfterCommit();
        auditor.record("user.create", "USER",
                saved.getId(), detail("email", email, "org_id", str(orgId), "app_id", str(appId)));
        return saved;
    }

    /** Suspends a user: every key beneath them resolves inactive once the fan-out lands. Idempotent. */
    @Transactional
    public void suspendUser(UUID userId) {
        setUserStatus(userId, AccountStatus.SUSPENDED);
    }

    /** Reactivates a suspended user: their keys resolve active again once the fan-out lands. Idempotent. */
    @Transactional
    public void reactivateUser(UUID userId) {
        setUserStatus(userId, AccountStatus.ACTIVE);
    }

    /** Replaces the user's limits with {@code limits} ({@code null} field = no limit); fans out. */
    @Transactional
    public User updateUserLimits(UUID userId, LimitSpec limits) {
        User user = requireUser(userId);
        LimitSpec l = orNone(limits);
        rejectPerLevelWindow(l);                                  // V21: reserved, never written
        limitWriteGuard.requireStoreToWrite(l);
        limitClamp.clamp("user " + user.getEmail(), l, null, user.getAppId(), user.getOrgId());   // ceiling: app? → org → global
        user.setConcurrencyLimit(l.concurrency());
        ruleWriter.projectUserLimits(userId, user.getOrgId(), user.getAppId(),
                l.rpm(), l.tpm(), l.budget(), windowName(currentWindowOf("user", userId)));
        reloadRulesAfterCommit();
        users.save(user);
        invalidateAfterCommit(apiKeys.findKeyHashesByUserId(userId));
        auditor.record("user.update_limits", "USER", userId, limitsDetail(l));
        return user;
    }

    private void setUserStatus(UUID userId, AccountStatus target) {
        User user = requireUser(userId);
        if (user.getStatus() == target) {
            return;   // idempotent
        }
        user.setStatus(target);
        users.save(user);
        invalidateAfterCommit(apiKeys.findKeyHashesByUserId(userId));
        auditor.record(target == AccountStatus.SUSPENDED ? "user.suspend" : "user.reactivate",
                "USER", userId, detail("email", user.getEmail()));
    }

    // ââ keys âââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââ

    @Transactional
    public IssuedKey issueKey(KeySpec spec) {
        UUID orgId = spec.orgId();
        UUID appId = spec.appId();
        UUID userId = spec.userId();

        // Resolve the chain from the most-specific parent and reject any spec that contradicts it, then
        // copy the validated chain onto the key â the resolver reads these ids directly, never re-deriving.
        if (userId != null) {
            User user = requireUser(userId);
            if (appId != null && !appId.equals(user.getAppId())) {
                throw chainViolation("key app_id " + appId + " â  user " + userId + "'s app_id " + user.getAppId());
            }
            if (orgId != null && !orgId.equals(user.getOrgId())) {
                throw chainViolation("key org_id " + orgId + " â  user " + userId + "'s org_id " + user.getOrgId());
            }
            appId = user.getAppId();
            orgId = user.getOrgId();
        } else if (appId != null) {
            App app = requireApp(appId);
            if (orgId != null && !orgId.equals(app.getOrgId())) {
                throw chainViolation("key org_id " + orgId + " â  app " + appId + "'s org_id " + app.getOrgId());
            }
            orgId = app.getOrgId();
        } else if (orgId != null) {
            requireOrg(orgId);
        }
        // else: fully standalone key (all parents null) â valid; that scope simply doesn't apply.

        // V34 - the kind refusal every door shares: required, no default, never UNCLASSIFIED.
        if (spec.kind() == null) {
            throw AdminException.badRequest(KeyKind.DECLARE_MESSAGE);
        }
        if (spec.kind() == KeyKind.UNCLASSIFIED) {
            throw AdminException.badRequest(
                    "unclassified records that nobody was asked - it cannot be declared; " + KeyKind.DECLARE_MESSAGE);
        }

        // The key door learns the tree: a declared home must exist, must not be the platform
        // root, and must lie inside THIS org's subtree - an out-of-subtree id answers exactly
        // like an unknown one, so the door confirms nothing about other tenants' trees. Absent
        // means the derived chain mirror (@PrePersist), the pre-field behaviour, kept because
        // the mirror is correct-by-construction and a refusal would break every existing
        // caller for zero gain. AUTHORITY NOTE: the org-door gate (ADMIN at the org) dominates
        // every path inside the org's subtree, so a separate Authz.allow check here is
        // provably redundant today; it becomes load-bearing only if a door ever admits
        // callers holding grants BELOW org level, and must be added in that slice.
        if (spec.scopeId() != null) {
            if (orgId == null) {
                throw AdminException.badRequest(
                        "a scope-homed key needs an organization - a standalone key has no tenant subtree to home in");
            }
            if (coreStore == null) {
                throw AdminException.badRequest(
                        "scope-homed issuance needs the core store, which is not available here");
            }
            var home = coreStore.loadPath(spec.scopeId())
                    .orElseThrow(() -> AdminException.notFound("unknown scope " + spec.scopeId()));
            if (home.target().kind() == dev.pointsman.gateway.core.scope.ScopeRef.Kind.PLATFORM) {
                throw AdminException.badRequest(
                        "a key cannot home at the platform root - keys live inside a tenant's subtree");
            }
            if (!home.contains(dev.pointsman.gateway.core.store.Derivation.orgScopeId(orgId))) {
                throw AdminException.notFound("unknown scope " + spec.scopeId());
            }
            // A key issued under an app homes INSIDE that app's group. Its chain position says
            // app X; a tree home under group Y would contradict it, and it would put the app
            // mirror - where the key's OWN limits attach (CoreProjector.projectKeyLimits) - off
            // the stored path, so a flag-on request would never meet them. The org check above
            // answers 404 to confirm nothing about other tenants; this one is inside the caller's
            // own tenant, so it says why.
            if (appId != null
                    && !home.contains(dev.pointsman.gateway.core.store.Derivation.appScopeId(appId))) {
                throw AdminException.badRequest("a key issued under an app homes inside that app's "
                        + "group: scope " + spec.scopeId() + " is not under the app's scope, so the "
                        + "key's chain position and its tree home would contradict each other - home "
                        + "it under the app, or issue it through the organization door");
            }
        }

        ApiKeyFactory.GeneratedKey gen = keyFactory.newKey();
        ApiKey key = new ApiKey(gen.keyHash(), gen.keyPrefix(), spec.kind(), spec.ownerAccountId());
        key.setLabel(spec.label());
        key.setUserId(userId);
        key.setAppId(appId);
        key.setOrgId(orgId);
        key.setScopeId(spec.scopeId());   // null keeps the @PrePersist derived mirror
        LimitSpec o = orNone(spec.overrides());
        limitWriteGuard.requireStoreToWrite(o);
        limitClamp.clamp("key", o, userId, appId, orgId);        // ceiling: user? → app? → org → global (chain resolved above)
        key.setConcurrencyLimit(o.concurrency());
        key.setAllowedModels(spec.allowedModels());
        // D-S2-2 semantics at issue time: a populated list is a real restriction (EXPLICIT);
        // null/empty means "no restriction here" (INHERIT) â never â-as-â.
        key.setAllowPolicy(spec.allowedModels() != null && !spec.allowedModels().isEmpty()
                ? AllowPolicyKind.EXPLICIT : AllowPolicyKind.INHERIT);
        key.setDefaultModel(spec.defaultModel());
        key.setExpiresAt(spec.expiresAt());
        apiKeys.save(key);
        ruleWriter.projectKeyLimits(key.getId(), key.getAppId(), key.getOrgId(),
                o.rpm(), o.tpm(), o.budget());
        ruleWriter.projectKeyAllow(key.getId(), key.getAppId(), key.getOrgId(),
                key.getAllowedModels());
        reloadPolicyAfterCommit();
        reloadRulesAfterCommit();
        auditor.record("key.issue", "API_KEY", key.getId(), detail("label", spec.label(),
                "key_prefix", gen.keyPrefix(), "org_id", str(orgId), "app_id", str(appId),
                "user_id", str(userId), "kind", key.getKind().name(),
                "owner_account_id", str(key.getOwnerAccountId())));
        return new IssuedKey(gen.rawKey(), key);
    }

    /** All keys under an org, any status (the admin listing). 404 for an unknown org. */
    @Transactional(readOnly = true)
    public List<ApiKey> listKeys(UUID orgId) {
        requireOrg(orgId);
        return apiKeys.findByOrgId(orgId);
    }

    /**
     * Rotates an ACTIVE key: atomically issues a <b>new</b> key copying the old key's full chain
     * ({@code org/app/user}), limit overrides, {@code model_limits}, {@code allowed_models}, and
     * {@code label}, and sets the old key's {@code expires_at = now + grace} â both keys work during the
     * grace window, then the old one expires. The new raw key is returned <b>once</b> (the standard
     * issuance contract). Only ACTIVE keys rotate: REVOKED (terminal) and SUSPENDED â 409, consistent
     * with the status model.
     *
     * <p>The old key's death at grace-end is exact (G09, September 2026 review): the bundle carries
     * {@code expires_at} and the auth filter judges it against the clock on every authentication, so
     * a bundle cached just before the deadline is refused at the deadline. The expiry-set
     * itself is pushed immediately via the single-sha invalidation ({@code expires_at} is a cached field).
     */
    @Transactional
    public IssuedKey rotateKey(UUID keyId, Duration grace) {
        ApiKey old = requireKey(keyId);
        if (old.getStatus() != KeyStatus.ACTIVE) {
            throw AdminException.conflict("cannot rotate a " + old.getStatus() + " key");
        }

        ApiKeyFactory.GeneratedKey gen = keyFactory.newKey();
        // V34: kind + owner CARRY - rotation is not a declaration, so UNCLASSIFIED rotates as
        // UNCLASSIFIED, and a personal key's bound survives its secret changing.
        ApiKey fresh = new ApiKey(gen.keyHash(), gen.keyPrefix(), old.getKind(), old.getOwnerAccountId());
        fresh.setLabel(old.getLabel());
        fresh.setUserId(old.getUserId());
        fresh.setAppId(old.getAppId());
        fresh.setOrgId(old.getOrgId());
        fresh.setConcurrencyLimit(old.getConcurrencyLimit());
        fresh.setAllowedModels(old.getAllowedModels());
        // V11 policy fields are part of the key's contract â a rotation is a NEW SECRET for the
        // SAME contract, so they copy like limits and the allow-list do.
        fresh.setAllowPolicy(old.getAllowPolicy());
        fresh.setDefaultModel(old.getDefaultModel());
        fresh.setResolutionUnknownModel(old.getResolutionUnknownModel());
        fresh.setResolutionOnDenied(old.getResolutionOnDenied());
        fresh.setSuccessorInheritsAllowlist(old.getSuccessorInheritsAllowlist());
        fresh.setFallbackMode(old.getFallbackMode());
        fresh.setRoutePreference(old.getRoutePreference());
        // Review finding 8.8: the key's HOME is part of the contract too. Left uncopied, the
        // @PrePersist derivation filled it with the chain mirror, so a key authored at a deep group
        // scope re-homed on rotation and everything anchored at that scope (a policy value, a limit
        // rule) stopped applying to the successor - a widening, live since deep homing shipped,
        // because rotation and deep homing were never exercised together. A null scope still
        // derives the mirror exactly as before: copying nothing leaves the default to decide.
        fresh.setScopeId(old.getScopeId());
        apiKeys.save(fresh);
        copyKeyLimitRules(old, fresh);
        reloadRulesAfterCommit();

        Instant graceEnd = Instant.now().plus(grace);
        old.setExpiresAt(graceEnd);
        old.setRotatedTo(fresh.getId());   // V36: the window is now VISIBLE - requests on the old
        apiKeys.save(old);                 // key carry a warning with the time remaining
        invalidateAfterCommit(List.of(old.getKeyHash()));   // expires_at is a cached bundle field

        // Both halves audited, linked via detail (the compliance story of a rotation is one unit).
        auditor.record("key.issue", "API_KEY", fresh.getId(), detail("label", fresh.getLabel(),
                "key_prefix", gen.keyPrefix(), "org_id", str(fresh.getOrgId()),
                "app_id", str(fresh.getAppId()), "user_id", str(fresh.getUserId()),
                "rotated_from", keyId.toString()));
        auditor.record("key.rotate", "API_KEY", keyId, detail("label", old.getLabel(),
                "rotated_to", fresh.getId().toString(), "grace_expires_at", graceEnd.toString()));

        return new IssuedKey(gen.rawKey(), fresh);
    }

    /** Revokes a key â terminal (a revoked key can never be reactivated). Idempotent. */
    @Transactional
    public void revokeKey(UUID keyId) {
        ApiKey key = requireKey(keyId);
        if (key.getStatus() == KeyStatus.REVOKED) {
            return;   // idempotent
        }
        key.setStatus(KeyStatus.REVOKED);
        apiKeys.save(key);
        invalidateAfterCommit(List.of(key.getKeyHash()));
        auditor.record("key.revoke", "API_KEY", keyId, detail("label", key.getLabel()));
    }

    /** Suspends a key â a reversible hold, unlike {@link #revokeKey}. Only an ACTIVE key can be suspended. */
    @Transactional
    public void suspendKey(UUID keyId) {
        ApiKey key = requireKey(keyId);
        if (key.getStatus() == KeyStatus.SUSPENDED) {
            return;   // idempotent
        }
        if (key.getStatus() != KeyStatus.ACTIVE) {
            throw AdminException.conflict("cannot suspend a " + key.getStatus() + " key");
        }
        key.setStatus(KeyStatus.SUSPENDED);
        apiKeys.save(key);
        invalidateAfterCommit(List.of(key.getKeyHash()));
        auditor.record("key.suspend", "API_KEY", keyId, detail("label", key.getLabel()));
    }

    /** Reactivates a suspended key. REVOKED/EXPIRED are terminal â reactivation is refused, so a kill
     *  can never be quietly undone by a status flip. */
    @Transactional
    public void reactivateKey(UUID keyId) {
        ApiKey key = requireKey(keyId);
        if (key.getStatus() == KeyStatus.ACTIVE) {
            return;   // idempotent
        }
        if (key.getStatus() != KeyStatus.SUSPENDED) {
            throw AdminException.conflict("cannot reactivate a " + key.getStatus() + " key");
        }
        key.setStatus(KeyStatus.ACTIVE);
        apiKeys.save(key);
        invalidateAfterCommit(List.of(key.getKeyHash()));
        auditor.record("key.reactivate", "API_KEY", keyId, detail("label", key.getLabel()));
    }

    /**
     * V34 enforcement - the owner-mutation fan-out, beside its org/app/user siblings: called by
     * {@code AdminAccountService} when an account's enabled flag CHANGES, so a disable (or a
     * re-enable) bites this account's personal keys on the next request rather than after a
     * cache lifetime. The resolver's TTLs remain the backstop when Redis is off.
     */
    @Transactional
    public void invalidateKeysOwnedBy(UUID accountId) {
        invalidateAfterCommit(apiKeys.findKeyHashesByOwnerAccountId(accountId));
    }

    /**
     * V34 - settles an UNCLASSIFIED key's kind, once. A DECLARED kind is immutable and the
     * refusal steers to reissue (409, the rules door's locked-shape steer). Resolving to
     * PERSONAL names the owner - a real {@code admin_accounts} row, validated here because the
     * column is a D3 flat pointer, not a foreign key. Resolving to SERVICE names nobody.
     * The entity's {@link ApiKey#classify} enforces the same rules; these checks exist to give
     * each refusal its HTTP status and message.
     */
    @Transactional
    public ApiKey classifyKey(UUID keyId, KeyKind declared, UUID ownerAccountId) {
        ApiKey key = requireKey(keyId);
        if (key.getKind() != KeyKind.UNCLASSIFIED) {
            throw AdminException.conflict("this key's kind was declared " + key.getKind()
                    + " at creation and is immutable - to change whose a credential is, reissue it");
        }
        if (declared == null || declared == KeyKind.UNCLASSIFIED) {
            throw AdminException.badRequest(
                    "unclassified records that nobody was asked - it cannot be declared; " + KeyKind.DECLARE_MESSAGE);
        }
        if (declared == KeyKind.PERSONAL) {
            if (ownerAccountId == null) {
                throw AdminException.badRequest(
                        "resolving to personal means naming the account this key is bounded by (owner_account_id)");
            }
            if (!adminAccounts.existsById(ownerAccountId)) {
                throw AdminException.badRequest("unknown account " + ownerAccountId
                        + " - a personal key's owner must be a real account");
            }
        } else if (ownerAccountId != null) {
            throw AdminException.badRequest(
                    "a service key has no owner - naming one while declaring service is a contradiction");
        }
        key.classify(declared, declared == KeyKind.PERSONAL ? ownerAccountId : null);
        apiKeys.save(key);
        invalidateAfterCommit(List.of(key.getKeyHash()));
        auditor.record("key.classify", "API_KEY", keyId, detail("kind", declared.name(),
                "owner_account_id", str(key.getOwnerAccountId())));
        return key;
    }

    /** Replaces the key's limit overrides with {@code limits} ({@code null} field = inherit); invalidates it. */
    @Transactional
    public ApiKey updateKeyLimits(UUID keyId, LimitSpec limits) {
        ApiKey key = requireKey(keyId);
        LimitSpec l = orNone(limits);
        rejectPerLevelWindow(l);                                  // V21: a key never had a window column
        limitWriteGuard.requireStoreToWrite(l);
        limitClamp.clamp("key", l, key.getUserId(), key.getAppId(), key.getOrgId());   // ceiling: user? -> app? -> org -> global
        key.setConcurrencyLimit(l.concurrency());
        ruleWriter.projectKeyLimits(keyId, key.getAppId(), key.getOrgId(),
                l.rpm(), l.tpm(), l.budget());
        reloadRulesAfterCommit();
        apiKeys.save(key);
        invalidateAfterCommit(List.of(key.getKeyHash()));
        auditor.record("key.update_limits", "API_KEY", keyId, limitsDetail(l));
        return key;
    }

    // ââ S2 allow-policy writes (REQ-S2-04/09/10/11) ââââââââââââââââââââââââââââ

    /** A policy write's result: the entity + the hygiene warnings (shadowed grants, dangling
     *  names). Warnings never fail the write (D-S2-4, ruled: warn + report). */
    public record PolicyWrite<T>(T entity, List<String> warnings) { }

    /** The scope level being written. */
    public enum Level { ORG, APP, USER, KEY }

    /**
     * Authors one level's allow policy (REQ-S2-08: same representation at every level). EXPLICIT
     * with an empty/null set is rejected â no code path may read â as â (REQ-S2-04); INHERIT
     * clears the set. Fan-out invalidation matches limit writes (REQ-S2-10): a stale cached
     * bundle must never serve an old allow-list.
     */
    @Transactional
    public PolicyWrite<?> updateAllowPolicy(Level level, UUID id, AllowPolicyKind kind,
                                            List<String> models) {
        if (kind == AllowPolicyKind.EXPLICIT && (models == null || models.isEmpty())) {
            throw new AdminException(HttpStatus.BAD_REQUEST, "invalid_request_error",
                    "allowlist_empty_invalid: an EXPLICIT allow-list must name at least one model "
                            + "â author the set, or use INHERIT for \"no restriction at this level\"");
        }
        List<String> stored = kind == AllowPolicyKind.EXPLICIT ? List.copyOf(models) : null;
        return switch (level) {
            case ORG -> {
                Organization org = requireOrg(id);
                org.setAllowPolicy(kind);
                org.setAllowedModels(stored);
                organizations.save(org);
                ruleWriter.projectScopeAllow(
                        dev.pointsman.gateway.core.store.Derivation.orgScopeId(id), stored);
                reloadPolicyAfterCommit();
                invalidateAfterCommit(apiKeys.findKeyHashesByOrgId(id));
                List<String> warnings = policyWarnings("org", stored,
                        AllowPolicy.of(kind, stored), AllowPolicy.inherit(),
                        AllowPolicy.inherit(), AllowPolicy.inherit());
                auditor.record("org.update_allow_policy", "ORGANIZATION", id,
                        policyDetail(kind, stored, warnings));
                yield new PolicyWrite<>(org, warnings);
            }
            case APP -> {
                App app = requireApp(id);
                app.setAllowPolicy(kind);
                app.setAllowedModels(stored);
                apps.save(app);
                ruleWriter.projectScopeAllow(
                        dev.pointsman.gateway.core.store.Derivation.appScopeId(id), stored);
                reloadPolicyAfterCommit();
                invalidateAfterCommit(apiKeys.findKeyHashesByAppId(id));
                List<String> warnings = policyWarnings("app", stored,
                        orgAllowOf(app.getOrgId()), AllowPolicy.of(kind, stored),
                        AllowPolicy.inherit(), AllowPolicy.inherit());
                auditor.record("app.update_allow_policy", "APP", id, policyDetail(kind, stored, warnings));
                yield new PolicyWrite<>(app, warnings);
            }
            case USER -> {
                User user = requireUser(id);
                user.setAllowPolicy(kind);
                user.setAllowedModels(stored);
                users.save(user);
                // NO policy_value projection for the user level ON PURPOSE - the Arc D
                // honest interim: a per-user row is a PRINCIPAL subject, PRINCIPAL means
                // principals.id, and users are not principals yet. The shadow reads this
                // level from the row; the stored rows arrive with the users projection.
                invalidateAfterCommit(apiKeys.findKeyHashesByUserId(id));
                List<String> warnings = policyWarnings("user", stored,
                        orgAllowOf(user.getOrgId()), appAllowOf(user.getAppId()),
                        AllowPolicy.of(kind, stored), AllowPolicy.inherit());
                auditor.record("user.update_allow_policy", "USER", id, policyDetail(kind, stored, warnings));
                yield new PolicyWrite<>(user, warnings);
            }
            case KEY -> {
                ApiKey key = requireKey(id);
                key.setAllowPolicy(kind);
                key.setAllowedModels(stored);
                apiKeys.save(key);
                ruleWriter.projectKeyAllow(key.getId(), key.getAppId(),
                        key.getOrgId(), stored);
                reloadPolicyAfterCommit();
                invalidateAfterCommit(List.of(key.getKeyHash()));
                List<String> warnings = policyWarnings("key", stored,
                        orgAllowOf(key.getOrgId()), appAllowOf(key.getAppId()),
                        userAllowOf(key.getUserId()), AllowPolicy.of(kind, stored));
                auditor.record("key.update_allow_policy", "API_KEY", id, policyDetail(kind, stored, warnings));
                yield new PolicyWrite<>(key, warnings);
            }
        };
    }

    /** Sets a key's default model + resolution/lifecycle policy overrides (null clears â global). */
    @Transactional
    public ApiKey updateKeyPolicy(UUID keyId, String defaultModel, String unknownModel,
                                  String onDenied, Boolean successorInherits) {
        return updateKeyPolicy(keyId, defaultModel, unknownModel, onDenied, successorInherits,
                null, null);
    }

    /** Full policy write incl. the V12 fallback directives (slice ② S9; null = clear → global). */
    @Transactional
    public ApiKey updateKeyPolicy(UUID keyId, String defaultModel, String unknownModel,
                                  String onDenied, Boolean successorInherits,
                                  String fallbackMode, String routePreference) {
        return updateKeyPolicy(keyId, defaultModel, unknownModel, onDenied, successorInherits, fallbackMode,
                routePreference, null);
    }

    /** V65: the full policy write including the omitted-model override (route | refuse; null = clear → global). */
    @Transactional
    public ApiKey updateKeyPolicy(UUID keyId, String defaultModel, String unknownModel,
                                  String onDenied, Boolean successorInherits,
                                  String fallbackMode, String routePreference, String omittedModel) {
        ApiKey key = requireKey(keyId);
        key.setResolutionOmittedModel(closedVocab("omitted_model", blankToNull(omittedModel), "route", "refuse"));
        key.setDefaultModel(blankToNull(defaultModel));
        // Two of these four fields went through closedVocab and two did not (found by the
        // schema-provenance audit, 2026-09-04): a misspelled unknown_model reached the V11 CHECK
        // and came back as a 500-shaped integrity error instead of this door's 400. The wall is
        // the door; the CHECK stays the backstop.
        key.setResolutionUnknownModel(closedVocab("unknown_model", blankToNull(unknownModel),
                "reject", "resolve-only", "fallback-to-allowed"));
        key.setResolutionOnDenied(closedVocab("on_denied", blankToNull(onDenied),
                "reject", "substitute"));
        key.setSuccessorInheritsAllowlist(successorInherits);
        key.setFallbackMode(closedVocab("fallback_mode", blankToNull(fallbackMode),
                "availability", "consistency"));
        key.setRoutePreference(closedVocab("route_preference", blankToNull(routePreference),
                "fastest", "cheapest", "balanced"));
        apiKeys.save(key);
        invalidateAfterCommit(List.of(key.getKeyHash()));   // REQ-S2-10: default/policy rides the bundle
        auditor.record("key.update_policy", "API_KEY", keyId, detail("default_model", defaultModel,
                "unknown_model", unknownModel, "on_denied", onDenied,
                "successor_inherits", successorInherits,
                "fallback_mode", fallbackMode, "route_preference", routePreference,
                "omitted_model", omittedModel));
        return key;
    }

    /**
     * V65: the tenant's default model for requests that name none (null or blank clears it). A key's own default wins.
     * The value is not checked against an allow-list here - like a key default, it is honoured per request only when it
     * is in the key's allowed set and capable of the request, and skipped otherwise. Every bundle of the organisation's
     * keys is invalidated, so the change applies on the next request.
     */
    @Transactional
    public Organization updateOrganizationDefaultModel(UUID orgId, String defaultModel) {
        Organization org = requireOrg(orgId);
        String value = blankToNull(defaultModel == null ? null : defaultModel.strip());
        if (value != null && value.length() > 200) {
            throw new AdminException(HttpStatus.BAD_REQUEST, "invalid_request_error",
                    "default_model must be at most 200 characters");
        }
        org.setDefaultModel(value);
        organizations.save(org);
        invalidateAfterCommit(apiKeys.findKeyHashesByOrgId(orgId));
        auditor.record("org.update_default_model", "ORGANIZATION", orgId,
                detail("default_model", value == null ? "none" : value));
        return org;
    }

    /** A tenant default model's reach over the organisation's ACTIVE keys (16 Oct 2026). */
    public record DefaultModelReach(long active, long inheriting, long ownDefault, long refusing) { }

    @Transactional(readOnly = true)
    public DefaultModelReach defaultModelReach(UUID orgId) {
        requireOrg(orgId);
        List<Object[]> rows = apiKeys.defaultModelReach(orgId, KeyStatus.ACTIVE);
        Object[] r = rows.isEmpty() ? new Object[] {0L, 0L, 0L} : rows.get(0);
        long active = ((Number) r[0]).longValue();
        long inheriting = ((Number) r[1]).longValue();
        return new DefaultModelReach(active, inheriting, active - inheriting, ((Number) r[2]).longValue());
    }

    /** Closed-vocabulary guard for per-key directive writes: null passes (= clear), anything
     *  else must match exactly — a silently stored typo would surface as a per-request 400
     *  on every call (the V12 CHECK would refuse it anyway; this gives the admin a clean 400). */
    /** Public for the allow-policy door (another package), which refuses through the same helper. */
    public static String closedVocab(String field, String value, String... allowed) {
        if (value == null) {
            return null;
        }
        String lower = value.toLowerCase(java.util.Locale.ROOT);
        for (String a : allowed) {
            if (a.equals(lower)) {
                return lower;
            }
        }
        throw new AdminException(HttpStatus.BAD_REQUEST, "invalid_request_error",
                "invalid " + field + " '" + value + "' - one of " + String.join("|", allowed));
    }

    /**
     * Write-time hygiene (never a rejection - D-S2-4), FOLDED INTO THE ONE CALCULATOR (Arc D
     * census, finding 1): the decision "will the runtime honour this grant" is answered by
     * EffectiveAllowSetCalculator over the chain as this write leaves it - the same successor
     * stand-in and lifecycle filter the request path applies. The hand-rolled walk this
     * replaces diverged in exactly one behaviour: a RETIRED grant with no stand-in got no
     * warning at all. Per-level NAMING of a shadowing level is presentation over the same
     * AllowPolicy values the calculator consumed (membership-equivalent for the shadow
     * question) - attribution, never a second decision. With no registry snapshot there is
     * nothing to compose against, so the attribution IS the report; warnings are hygiene,
     * not enforcement.
     */
    private List<String> policyWarnings(String writtenLevel, List<String> written,
                                        AllowPolicy orgAllow, AllowPolicy appAllow,
                                        AllowPolicy userAllow, AllowPolicy keyAllow) {
        if (written == null || written.isEmpty()) {
            return List.of();
        }
        dev.pointsman.gateway.registry.RegistrySnapshot snapshot = modelRegistry.snapshot();
        EffectiveAllowSet allowSet = snapshot == null ? null
                : allowSetCalculator.compute(new IdentityBundle(null, true, null, null, null,
                        IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                        IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                        orgAllow, appAllow, userAllow, keyAllow, null, null, null, null),
                        snapshot);
        List<Map.Entry<String, AllowPolicy>> levels = List.of(
                Map.entry("org", orgAllow), Map.entry("app", appAllow),
                Map.entry("user", userAllow), Map.entry("key", keyAllow));

        List<String> warnings = new java.util.ArrayList<>();
        for (String model : written) {
            boolean dangling = snapshot != null && snapshot.models().get(model) == null;
            if (dangling) {
                warnings.add("dangling_model_warning: '" + model + "' is unknown to the "
                        + "registry - the grant is inert at runtime until the model is registered");
            }
            if (allowSet != null && !dangling) {
                boolean effective = allowSet.members().containsKey(model)
                        || allowSet.members().values().stream().anyMatch(m ->
                                m.provenances().stream().anyMatch(p ->
                                        p instanceof EffectiveAllowSet.Provenance.InheritedFrom inh
                                                && inh.retiredName().equals(model)));
                if (effective) {
                    continue;
                }
                String successor = allowSet.droppedRetired().get(model);
                if (successor != null) {
                    warnings.add("retired_model_warning: '" + model + "' is RETIRED"
                            + (successor.isEmpty() ? " with no successor"
                               : " and its successor '" + successor + "' does not stand in")
                            + " - the grant is inert at runtime");
                    continue;
                }
            }
            for (Map.Entry<String, AllowPolicy> level : levels) {
                if (level.getKey().equals(writtenLevel)) {
                    continue;
                }
                if (level.getValue() instanceof AllowPolicy.Explicit(java.util.Set<String> set)
                        && !set.contains(model)) {
                    warnings.add("shadowed_grant_warning: '" + model + "' granted at "
                            + writtenLevel + " is excluded by the " + level.getKey()
                            + " level's allow-list - the runtime intersection will drop it");
                }
            }
        }
        return List.copyOf(warnings);
    }

    /** One level's stored allow policy, for the warning chain; absent id or row = Inherit. */
    private AllowPolicy orgAllowOf(UUID orgId) {
        return orgId == null ? AllowPolicy.inherit()
                : organizations.findById(orgId)
                        .map(o -> AllowPolicy.of(o.getAllowPolicy(), o.getAllowedModels()))
                        .orElse(AllowPolicy.inherit());
    }

    private AllowPolicy appAllowOf(UUID appId) {
        return appId == null ? AllowPolicy.inherit()
                : apps.findById(appId)
                        .map(a -> AllowPolicy.of(a.getAllowPolicy(), a.getAllowedModels()))
                        .orElse(AllowPolicy.inherit());
    }

    private AllowPolicy userAllowOf(UUID userId) {
        return userId == null ? AllowPolicy.inherit()
                : users.findById(userId)
                        .map(u -> AllowPolicy.of(u.getAllowPolicy(), u.getAllowedModels()))
                        .orElse(AllowPolicy.inherit());
    }

    private static Map<String, Object> policyDetail(AllowPolicyKind kind, List<String> models,
                                                    List<String> warnings) {
        return detail("allow_policy", kind.name(), "allowed_models", models,
                "warnings", warnings.isEmpty() ? null : warnings);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    // ââ invalidation âââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââ

    /**
     * Invalidates the given cached bundles everywhere, <b>after this transaction commits</b>. Inside a
     * transaction the work is deferred via {@link TransactionSynchronization#afterCommit()} â firing early
     * would let a racing resolver re-read the old row post-eviction and re-cache it stale for a full TTL,
     * and a rollback must invalidate nothing. Without an active transaction (plain calls in tests) the
     * write is already committed, so it fires immediately. No-op when Redis is disabled (no invalidator
     * bean): single-instance mode, where the resolver's TTL bounds staleness.
     */
    private void invalidateAfterCommit(List<String> keyHashes) {
        if (keyHashes.isEmpty()) {
            return;
        }
        // The LOCAL L1 evict is unconditional: with Redis disabled there is no invalidator and no
        // pub/sub loop-back, so this is the ONLY thing standing between an admin write (revoke,
        // limit, allow-policy) and up to l1-ttl-seconds of stale serving (REQ-S2-10 / gap G-3).
        // With Redis enabled it also closes the same-instance commitâpub/sub delivery window;
        // the listener's later evict of the same hash is a harmless no-op.
        Runnable evict = () -> {
            keyHashes.forEach(resolver::evictLocal);
            if (invalidator != null) {
                invalidator.invalidateAll(keyHashes);   // L2 + every other instance's L1
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evict.run();
                }
            });
        } else {
            evict.run();
        }
    }

    // ââ helpers ââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââââ

    /** Null-tolerant key/value detail map (Map.of rejects nulls; audit detail is sparse by nature). */
    private static Map<String, Object> detail(Object... kv) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            if (kv[i + 1] != null) {
                m.put((String) kv[i], kv[i + 1]);
            }
        }
        return m;
    }


    /**
     * The {@code budget_window} wire field stays rejected, with its POST-FLIP reason: the window
     * rides the budget RULE now (monthly by the writer's default, preserved on update), so a
     * value here would either be ignored - a 200 that does nothing IS the lie (the V21 ruling,
     * unchanged) - or silently move a running budget's reset mid-period. Changing a window is a
     * rule edit, not a limits-box write.
     */
    private static void rejectPerLevelWindow(LimitSpec l) {
        if (l.budgetWindow() != null) {
            throw new AdminException(HttpStatus.BAD_REQUEST, "invalid_request_error",
                    "budget_window is not a limits write field - the window rides the budget rule "
                            + "(monthly by default, preserved on update); remove the field from "
                            + "the request");
        }
    }

    private static Map<String, Object> limitsDetail(LimitSpec l) {
        return detail("rpm", l.rpm(), "tpm", l.tpm(), "budget", l.budget(),
                "concurrency", l.concurrency());
    }

    // ── Slice 2a: the effective-limits read (set vs. effective per metric, resolved through the same
    //    LimitClamp the write path uses). Cheap — a node + its ≤3 ancestors, all by primary key. ──

    /** An org's effective limits (its only ceiling is the engine global). */
    @Transactional(readOnly = true)
    public LimitClamp.EffectiveLimits effectiveOrgLimits(UUID orgId) {
        Organization o = requireOrg(orgId);
        return limitClamp.effectiveFor(ownOf("org", orgId, o.getConcurrencyLimit()),
                null, null, null);
    }

    /** An app's effective limits (ceiling: its org → global). */
    @Transactional(readOnly = true)
    public LimitClamp.EffectiveLimits effectiveAppLimits(UUID appId) {
        App a = requireApp(appId);
        return limitClamp.effectiveFor(ownOf("app", appId, a.getConcurrencyLimit()),
                null, null, a.getOrgId());
    }

    /** A user's effective limits (ceiling: its app? → org → global). */
    @Transactional(readOnly = true)
    public LimitClamp.EffectiveLimits effectiveUserLimits(UUID userId) {
        User u = requireUser(userId);
        return limitClamp.effectiveFor(ownOf("user", userId, u.getConcurrencyLimit()),
                null, u.getAppId(), u.getOrgId());
    }

    /** A key's effective limits (ceiling: its user? → app? → org → global). Keys carry no budget window. */
    @Transactional(readOnly = true)
    public LimitClamp.EffectiveLimits effectiveKeyLimits(UUID keyId) {
        ApiKey k = requireKey(keyId);
        return limitClamp.effectiveFor(ownOf("key", keyId, k.getConcurrencyLimit()),
                k.getUserId(), k.getAppId(), k.getOrgId());
    }

    /** A node's own limits as a spec - the values now READ FROM ITS RULES (the only place they
     *  live), concurrency from its surviving column. */
    private LimitSpec ownOf(String level, UUID rowId, Integer concurrency) {
        return new LimitSpec(ruleBudgetOf(level, "rpm", rowId), ruleBudgetOf(level, "tpm", rowId),
                ruleDecimalOf(level, "budget", rowId), concurrency,
                currentWindowOf(level, rowId));   // the budget RULE's own window, for the badge
    }

    /** A node's own limits as a spec (budget window is not part of the magnitude resolution). */
    private static LimitSpec own(Integer rpm, Integer tpm, BigDecimal budget, Integer concurrency) {
        return new LimitSpec(rpm, tpm, budget, concurrency, null);
    }

    private static String str(UUID id) {
        return id == null ? null : id.toString();
    }

    // ── THE RULES' DOOR (list / create / delete per scope) ──────────────────────────
    // Everything the engine gained is expressible by writing a row; these are the endpoints'
    // service half, adding nothing but the door: the construction refusals live in the domain
    // constructor, the honesty clamp in LimitClamp, the reload in reloadRulesAfterCommit and
    // the audit in the same transaction - all properties the write path already had.

    /** A rule as the wire says it, before it has an id or a scope: the service supplies both.
     *  {@code actionAppliesTo} is derived from the counting dimension (session > principal >
     *  credential > scope) - it is descriptive vocabulary, not enforcement. */
    public record LimitRuleDraft(java.util.Map<dev.pointsman.gateway.core.limit.LimitAttribute, String> appliesWhen,
                                 java.util.List<dev.pointsman.gateway.core.limit.LimitAttribute> countBy,
                                 dev.pointsman.gateway.core.limit.LimitAmount amount,
                                 BigDecimal budget,
                                 dev.pointsman.gateway.core.limit.LimitWindow window,
                                 dev.pointsman.gateway.core.limit.LimitAction action,
                                 java.time.Duration actionDuration,
                                 String degradeTo) {

        dev.pointsman.gateway.core.limit.LimitRule toRule(UUID id, UUID scopeId) {
            var countByOrEmpty = countBy == null ? java.util.List.<dev.pointsman.gateway.core.limit.LimitAttribute>of() : countBy;
            dev.pointsman.gateway.core.limit.LimitAttribute appliesTo =
                    countByOrEmpty.contains(dev.pointsman.gateway.core.limit.LimitAttribute.SESSION)
                            ? dev.pointsman.gateway.core.limit.LimitAttribute.SESSION
                            : countByOrEmpty.contains(dev.pointsman.gateway.core.limit.LimitAttribute.PRINCIPAL)
                            ? dev.pointsman.gateway.core.limit.LimitAttribute.PRINCIPAL
                            : countByOrEmpty.contains(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL)
                            ? dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL
                            : dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE;
            return new dev.pointsman.gateway.core.limit.LimitRule(id, scopeId, appliesWhen, countByOrEmpty,
                    amount, budget, window, action, appliesTo, actionDuration, degradeTo);
        }
    }

    /** One listed rule: local ({@code inheritedFrom} null) or an ancestor's, and - for a local
     *  rule that composes with an inherited one - the id of the BINDING composable ancestor
     *  rule, so the screen can render the pair without reimplementing identity. */
    public record ScopedRule(dev.pointsman.gateway.core.limit.LimitRule rule, String inheritedFrom,
                             UUID composesWith) { }

    /** The scope and labelled ancestor chain of a door level. Org rules see root above them;
     *  app rules see org, then root. */
    private record DoorScope(UUID scopeId, java.util.List<java.util.Map.Entry<String, UUID>> ancestors,
                             String auditTarget) { }

    private final dev.pointsman.gateway.core.store.CoreStore coreStore;

    private DoorScope doorScope(String level, UUID rowId) {
        return switch (level) {
            // Arc A: the tree-scope door. The id IS the scope; ancestors come from the loaded
            // path, so the clamp walks the REAL tree rather than the org/app derivation - which
            // is what lets a budget at a subproject be clamped by its project, team, and tenant.
            case "scope" -> {
                var path = coreStore.loadPath(rowId)
                        .orElseThrow(() -> AdminException.notFound("unknown scope " + rowId));
                var refs = path.fromTargetToRoot();
                var ancestors = new java.util.ArrayList<java.util.Map.Entry<String, UUID>>();
                for (int i = 1; i < refs.size(); i++) {
                    ancestors.add(java.util.Map.entry(
                            refs.get(i).kind().name().toLowerCase(java.util.Locale.ROOT),
                            refs.get(i).id()));
                }
                yield new DoorScope(rowId, java.util.List.copyOf(ancestors), "SCOPE");
            }
            case "org" -> {
                requireOrg(rowId);
                yield new DoorScope(dev.pointsman.gateway.core.store.Derivation.orgScopeId(rowId),
                        java.util.List.of(java.util.Map.entry("root",
                                dev.pointsman.gateway.core.store.Derivation.rootScopeId())),
                        "ORGANIZATION");
            }
            case "app" -> {
                App app = requireApp(rowId);
                yield new DoorScope(dev.pointsman.gateway.core.store.Derivation.appScopeId(rowId),
                        java.util.List.of(
                                java.util.Map.entry("org",
                                        dev.pointsman.gateway.core.store.Derivation.orgScopeId(app.getOrgId())),
                                java.util.Map.entry("root",
                                        dev.pointsman.gateway.core.store.Derivation.rootScopeId())),
                        "APP");
            }
            default -> throw AdminException.badRequest("no rules door for level " + level);
        };
    }

    private java.util.List<dev.pointsman.gateway.core.limit.LimitRule> rulesAtScope(UUID scopeId) {
        return limitRules.findByScopeIdIn(java.util.List.of(scopeId)).stream()
                .map(dev.pointsman.gateway.core.store.LimitRuleEntity::toDomain)
                .sorted(java.util.Comparator.comparing(r -> r.id().toString()))
                .toList();
    }

    /** Local rules first, then each ancestor's marked with its level. The server identifies
     *  composure: a local rule that composes with inherited ones carries the id of the TIGHTEST
     *  such ancestor rule - the number that binds - since the client must not reimplement
     *  identity. Stacking rules are independent and carry nothing. */
    @Transactional(readOnly = true)
    public java.util.List<ScopedRule> listLimitRules(String level, UUID rowId) {
        DoorScope door = doorScope(level, rowId);
        java.util.List<ScopedRule> out = new java.util.ArrayList<>();
        java.util.List<dev.pointsman.gateway.core.limit.LimitRule> local = rulesAtScope(door.scopeId());
        record Inherited(String from, dev.pointsman.gateway.core.limit.LimitRule rule) { }
        java.util.List<Inherited> inherited = new java.util.ArrayList<>();
        for (var ancestor : door.ancestors()) {
            for (var rule : rulesAtScope(ancestor.getValue())) {
                inherited.add(new Inherited(ancestor.getKey(), rule));
            }
        }
        for (var rule : local) {
            UUID composesWith = inherited.stream()
                    .filter(i -> rule.composesAcrossScopes(i.rule()))
                    .min(java.util.Comparator.comparing(i -> i.rule().budget()))
                    .map(i -> i.rule().id())
                    .orElse(null);
            out.add(new ScopedRule(rule, null, composesWith));
        }
        for (var i : inherited) {
            out.add(new ScopedRule(i.rule(), i.from(), null));
        }
        return out;
    }

    public record RulePage(java.util.List<ScopedRule> items, long total, int page, int size,
                           java.util.List<ScopedRule> references) { }

    /** Database-backed browse; composure enrichment is limited to shapes named on the current page. */
    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public RulePage pageLimitRules(String level, UUID rowId, int page, int size, String search) {
        DoorScope door = doorScope(level, rowId);
        var request = dev.pointsman.gateway.api.admin.AdminPaging.browse(page,size,search,org.springframework.data.domain.Sort.unsorted());
        var scopes = new java.util.ArrayList<UUID>(); scopes.add(door.scopeId());
        var labels = new java.util.HashMap<UUID,String>();
        door.ancestors().forEach(a -> { scopes.add(a.getValue()); labels.put(a.getValue(),a.getKey()); });
        var rows = limitRules.browse(scopes,door.scopeId(),search.strip().toLowerCase(java.util.Locale.ROOT),request);
        var localIds = rows.stream().map(dev.pointsman.gateway.core.store.LimitRuleEntity::toDomain)
                .filter(r -> r.scopeId().equals(door.scopeId())).map(dev.pointsman.gateway.core.limit.LimitRule::id).toList();
        var ancestors = door.ancestors().stream().map(java.util.Map.Entry::getValue).toList();
        var refs = java.util.List.<dev.pointsman.gateway.core.limit.LimitRule>of();
        if (!localIds.isEmpty() && !ancestors.isEmpty()) {
            var found = limitRules.matchingAncestors(ancestors,localIds,org.springframework.data.domain.PageRequest.of(0,1000));
            if (found.getTotalElements() > 1000) throw AdminException.badRequest("Too many matching inherited rules for one page; reduce page size");
            refs = found.stream().map(dev.pointsman.gateway.core.store.LimitRuleEntity::toDomain).toList();
        }
        var inherited = refs;
        var items = rows.stream().map(dev.pointsman.gateway.core.store.LimitRuleEntity::toDomain).map(r -> {
            UUID binding = r.scopeId().equals(door.scopeId()) ? inherited.stream().filter(r::composesAcrossScopes)
                    .min(java.util.Comparator.comparing(dev.pointsman.gateway.core.limit.LimitRule::budget)
                    .thenComparing(r2 -> r2.id().toString())).map(dev.pointsman.gateway.core.limit.LimitRule::id).orElse(null) : null;
            return new ScopedRule(r,labels.get(r.scopeId()),binding);
        }).toList();
        return new RulePage(items,rows.getTotalElements(),page,size,refs.stream().map(r -> new ScopedRule(r,labels.get(r.scopeId()),null)).toList());
    }

    /** The door's create: construction refusals (400), same-shape conflict (409, naming the
     *  existing rule so a client can steer the user to it), the honesty clamp (400, naming the
     *  ancestor and its number), then the row, the same-tx audit and the after-commit reload. */
    @Transactional
    public dev.pointsman.gateway.core.limit.LimitRule createLimitRule(String level, UUID rowId,
                                                                LimitRuleDraft draft) {
        DoorScope door = doorScope(level, rowId);
        limitWriteGuard.requireStore();   // a rule always configures; nothing may store an unenforceable one
        dev.pointsman.gateway.core.limit.LimitRule rule;
        try {
            rule = draft.toRule(UUID.randomUUID(), door.scopeId());
        } catch (IllegalArgumentException e) {
            throw AdminException.badRequest(e.getMessage());   // the record's own refusals, as 400s
        }
        for (var existing : rulesAtScope(door.scopeId())) {
            if (rule.sameCounterShape(existing)) {
                throw AdminException.conflict("a rule with this exact shape already exists at "
                        + "this scope (rule " + existing.id() + ", value "
                        + existing.budget().stripTrailingZeros().toPlainString()
                        + ") - same-shape rules compose, so edit that rule rather than adding "
                        + "a second number");
            }
        }
        limitClamp.clampRule(rule, door.ancestors().stream()
                .map(a -> new dev.pointsman.gateway.identity.LimitClamp.AncestorRules(
                        a.getKey(), rulesAtScope(a.getValue())))
                .toList());
        limitRules.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(rule));
        auditor.record("limit_rule.create", door.auditTarget(), rowId,
                detail("rule_id", rule.id().toString(), "action", rule.action().name(),
                        "amount", rule.amount().name(),
                        "value", rule.budget().stripTrailingZeros().toPlainString()));
        reloadRulesAfterCommit();
        return rule;
    }

    /**
     * The door's update - where the same-shape conflict's steer now points. What may change:
     * THE NUMBER, and the fields that belong to the action (a halt's duration, a degrade's
     * target). Shape may not: amount, window, applies_when, count_by and action are what make
     * this counter THIS counter - {@code sameCounterShape} in its third role, now as the
     * immutability predicate. AN ACTION CHANGE IS REFUSED AS A SHAPE CHANGE, by ruling: the
     * action is part of the counter's identity (a warn and a block over the same traffic are
     * different counters - the ladder's own finding), the composable-ancestor set differs per
     * action, and an in-place flip would silently reinterpret an alarm's accumulated history
     * as a wall's under the same key. The honest operation is create-and-delete, which the
     * door already offers, each half carrying its own validations.
     *
     * <p>The body is the COMPLETE statement of the rule (the create shape): shape fields must
     * match, mutable fields land as sent. The stored {@code actionAppliesTo} is preserved -
     * descriptive vocabulary, not the client's to churn through an update.
     */
    @Transactional
    public dev.pointsman.gateway.core.limit.LimitRule updateLimitRule(String level, UUID rowId,
                                                                UUID ruleId, LimitRuleDraft draft) {
        DoorScope door = doorScope(level, rowId);
        limitWriteGuard.requireStore();   // same refusal as create: an updated number is still a configured limit
        var entity = limitRules.findById(ruleId)
                .orElseThrow(() -> AdminException.notFound("unknown rule " + ruleId));
        dev.pointsman.gateway.core.limit.LimitRule existing = entity.toDomain();
        if (!existing.scopeId().equals(door.scopeId())) {
            refuseForeignOrInherited(door, existing, ruleId, "update");
        }
        dev.pointsman.gateway.core.limit.LimitRule proposed;
        try {
            proposed = draft.toRule(existing.id(), existing.scopeId());
        } catch (IllegalArgumentException e) {
            throw AdminException.badRequest(e.getMessage());   // the record's own refusals, as 400s
        }
        if (!proposed.sameCounterShape(existing)) {
            boolean actionChanged = proposed.action() != existing.action();
            throw AdminException.badRequest("update may change the number and the action's own "
                    + "fields (duration, degrade target) - never the shape: amount, window, "
                    + "applies_when, count_by and action are what make this counter this counter"
                    + (actionChanged
                            ? "; an action change is a DIFFERENT rule under the identity ruling "
                            + "(a warn and a block over the same traffic are different counters) "
                            + "- create the new rule and delete this one"
                            : ""));
        }
        dev.pointsman.gateway.core.limit.LimitRule updated;
        try {
            updated = new dev.pointsman.gateway.core.limit.LimitRule(existing.id(), existing.scopeId(),
                    existing.appliesWhen(), existing.countBy(), existing.amount(),
                    proposed.budget(), existing.window(), existing.action(),
                    existing.actionAppliesTo(), proposed.actionDuration(), proposed.degradeTo());
        } catch (IllegalArgumentException e) {
            throw AdminException.badRequest(e.getMessage());
        }
        limitClamp.clampRule(updated, door.ancestors().stream()
                .map(a -> new dev.pointsman.gateway.identity.LimitClamp.AncestorRules(
                        a.getKey(), rulesAtScope(a.getValue())))
                .toList());
        limitRules.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(updated));
        auditor.record("limit_rule.update", door.auditTarget(), rowId,
                detail("rule_id", ruleId.toString(),
                        "value", updated.budget().stripTrailingZeros().toPlainString()));
        reloadRulesAfterCommit();
        return updated;
    }

    /** The shared refusal posture for a rule that is not this scope's: an ancestor's refuses by
     *  name - provenance is not editable downward - and anything else 404s as missing. */
    private void refuseForeignOrInherited(DoorScope door,
                                          dev.pointsman.gateway.core.limit.LimitRule rule,
                                          UUID ruleId, String verb) {
        String from = door.ancestors().stream()
                .filter(a -> a.getValue().equals(rule.scopeId()))
                .map(java.util.Map.Entry::getKey).findFirst().orElse(null);
        if (from != null) {
            throw new AdminException(org.springframework.http.HttpStatus.FORBIDDEN,
                    "forbidden_error", "rule " + ruleId + " is inherited from the " + from
                    + " scope - provenance is not editable downward; " + verb + " it there");
        }
        throw AdminException.notFound("unknown rule " + ruleId);   // foreign: 404-as-missing
    }

    /** The door's delete: local rules only. An ancestor's rule refuses by name - provenance is
     *  not editable downward - and a rule from anywhere else 404s as missing (no probing). */
    @Transactional
    public void deleteLimitRule(String level, UUID rowId, UUID ruleId) {
        DoorScope door = doorScope(level, rowId);
        var entity = limitRules.findById(ruleId)
                .orElseThrow(() -> AdminException.notFound("unknown rule " + ruleId));
        dev.pointsman.gateway.core.limit.LimitRule rule = entity.toDomain();
        if (!rule.scopeId().equals(door.scopeId())) {
            refuseForeignOrInherited(door, rule, ruleId, "delete");
        }
        limitRules.delete(entity);
        auditor.record("limit_rule.delete", door.auditTarget(), rowId,
                detail("rule_id", ruleId.toString()));
        reloadRulesAfterCommit();
    }

    private ApiKey requireKey(UUID id) {
        return apiKeys.findById(id).orElseThrow(() -> AdminException.notFound("unknown key " + id));
    }

    private Organization requireOrg(UUID id) {
        return organizations.findById(id).orElseThrow(() -> AdminException.notFound("unknown organization " + id));
    }

    private App requireApp(UUID id) {
        return apps.findById(id).orElseThrow(() -> AdminException.notFound("unknown app " + id));
    }

    private User requireUser(UUID id) {
        return users.findById(id).orElseThrow(() -> AdminException.notFound("unknown user " + id));
    }

    private static LimitSpec orNone(LimitSpec limits) {
        return limits != null ? limits : LimitSpec.NONE;
    }

    private static AdminException chainViolation(String message) {
        return new AdminException(HttpStatus.BAD_REQUEST, "invalid_request_error",
                "Inconsistent identity chain: " + message);
    }
}
