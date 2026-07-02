package io.illg.gateway.identity;

import io.illg.gateway.tenancy.AdminAuditor;
import io.illg.gateway.tenancy.AdminException;
import io.illg.gateway.tenancy.BudgetReset;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import io.illg.gateway.tenancy.UsageEventRepository;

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
 * Control-plane CRUD for the four-level identity hierarchy ({@code organizations → apps → users →
 * api_keys}). It enforces <b>D3 chain integrity at write time</b>: the parent chain is validated and then
 * <b>copied onto the row</b>, so {@link IdentityResolver} can do its flat, join-free fetch on the auth hot
 * path (authoritative-on-key) and never has to re-derive the chain. A contradictory spec — e.g. a key
 * whose {@code org_id} ≠ its user's {@code org_id} — is rejected here, never persisted to drift.
 *
 * <h2>Cache invalidation — every mutating path, after commit</h2>
 * Every mutation of an existing row ends by invalidating the affected cached bundles everywhere: a key
 * mutation invalidates its one hash; a parent mutation (org/app/user status or limits) <b>fans out</b> to
 * every key beneath the parent, enumerated by the D3-denormalized {@code org_id/app_id/user_id} columns
 * ({@link ApiKeyRepository#findKeyHashesByOrgId} et al). The invalidation fires {@code afterCommit}, never
 * inside the transaction — invalidating early lets a racing resolver re-read the <em>old</em> row after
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
    private final IdentityInvalidator invalidator;   // null when illg.redis.enabled=false → TTL backstop only

    public IdentityAdminService(OrganizationRepository organizations, AppRepository apps,
                                UserRepository users, ApiKeyRepository apiKeys, ApiKeyFactory keyFactory,
                                UsageEventRepository usageEvents, AdminAuditor auditor,
                                Optional<IdentityInvalidator> invalidator) {
        this.organizations = organizations;
        this.apps = apps;
        this.users = users;
        this.apiKeys = apiKeys;
        this.keyFactory = keyFactory;
        this.usageEvents = usageEvents;
        this.auditor = auditor;
        this.invalidator = invalidator.orElse(null);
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
     * limits; {@code allowedModels}/{@code modelLimits} are the allow-list + per-model buckets.
     */
    public record KeySpec(String label, UUID userId, UUID appId, UUID orgId, LimitSpec overrides,
                          List<String> allowedModels, Map<String, ModelLimit> modelLimits, Instant expiresAt) {
    }

    /** A freshly issued key: the raw secret to show <b>once</b> + the persisted row. */
    public record IssuedKey(String rawKey, ApiKey key) {
    }

    // ── organizations ──────────────────────────────────────────────────────────

    @Transactional
    public Organization createOrganization(String name, LimitSpec limits) {
        Organization org = new Organization(name);
        LimitSpec l = orNone(limits);
        org.setRpmLimit(l.rpm());
        org.setTpmLimit(l.tpm());
        org.setMaxBudget(l.budget());
        org.setConcurrencyLimit(l.concurrency());
        org.setBudgetWindow(l.budgetWindow());
        Organization saved = organizations.save(org);
        auditor.record("org.create", "ORGANIZATION", saved.getId(), detail("name", name));
        return saved;
    }

    /** All organizations (the admin listing). */
    @Transactional(readOnly = true)
    public List<Organization> listOrganizations() {
        return organizations.findAll();
    }

    /**
     * Spend vs. budget for an org in the current calendar month (UTC) — a <b>reporting</b> sum over the
     * usage ledger, deliberately calendar-aligned like the legacy summary. It makes no enforcement claim:
     * the budget cap itself is enforced over the engine's configured tumbling window.
     */
    @Transactional(readOnly = true)
    public UsageSummary usageSummary(UUID orgId) {
        Organization org = requireOrg(orgId);
        Instant monthStart = YearMonth.now(ZoneOffset.UTC).atDay(1).atStartOfDay().toInstant(ZoneOffset.UTC);
        BigDecimal spent = usageEvents.sumCostByOrgIdSince(orgId, monthStart);
        return new UsageSummary(orgId, org.getName(), spent, org.getMaxBudget(),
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
        org.setRpmLimit(l.rpm());
        org.setTpmLimit(l.tpm());
        org.setMaxBudget(l.budget());
        org.setConcurrencyLimit(l.concurrency());
        org.setBudgetWindow(l.budgetWindow());
        organizations.save(org);
        invalidateAfterCommit(apiKeys.findKeyHashesByOrgId(orgId));
        auditor.record("org.update_limits", "ORGANIZATION", orgId, limitsDetail(l));
        return org;
    }

    private void setOrgStatus(UUID orgId, AccountStatus target) {
        Organization org = requireOrg(orgId);
        if (org.getStatus() == target) {
            return;   // idempotent — nothing changed, nothing to invalidate
        }
        org.setStatus(target);
        organizations.save(org);
        invalidateAfterCommit(apiKeys.findKeyHashesByOrgId(orgId));
        auditor.record(target == AccountStatus.SUSPENDED ? "org.suspend" : "org.reactivate",
                "ORGANIZATION", orgId, detail("name", org.getName()));
    }

    // ── apps ───────────────────────────────────────────────────────────────────

    @Transactional
    public App createApp(UUID orgId, String name, LimitSpec limits) {
        requireOrg(orgId);
        App app = new App(name, orgId);
        LimitSpec l = orNone(limits);
        app.setRpmLimit(l.rpm());
        app.setTpmLimit(l.tpm());
        app.setMaxBudget(l.budget());
        app.setConcurrencyLimit(l.concurrency());
        app.setBudgetWindow(l.budgetWindow());
        App saved = apps.save(app);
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
        app.setRpmLimit(l.rpm());
        app.setTpmLimit(l.tpm());
        app.setMaxBudget(l.budget());
        app.setConcurrencyLimit(l.concurrency());
        app.setBudgetWindow(l.budgetWindow());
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

    // ── users ──────────────────────────────────────────────────────────────────

    @Transactional
    public User createUser(UUID orgId, UUID appId, String email, LimitSpec limits) {
        // D3: an app-scoped user's org is authoritatively the app's org; reject a contradicting orgId.
        if (appId != null) {
            App app = requireApp(appId);
            if (orgId != null && !orgId.equals(app.getOrgId())) {
                throw chainViolation("user org_id " + orgId + " ≠ app " + appId + "'s org_id " + app.getOrgId());
            }
            orgId = app.getOrgId();
        } else if (orgId != null) {
            requireOrg(orgId);
        }
        User user = new User(email, orgId, appId);
        LimitSpec l = orNone(limits);
        user.setRpmLimit(l.rpm());
        user.setTpmLimit(l.tpm());
        user.setMaxBudget(l.budget());
        user.setConcurrencyLimit(l.concurrency());
        user.setBudgetWindow(l.budgetWindow());
        User saved = users.save(user);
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
        user.setRpmLimit(l.rpm());
        user.setTpmLimit(l.tpm());
        user.setMaxBudget(l.budget());
        user.setConcurrencyLimit(l.concurrency());
        user.setBudgetWindow(l.budgetWindow());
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

    // ── keys ───────────────────────────────────────────────────────────────────

    @Transactional
    public IssuedKey issueKey(KeySpec spec) {
        UUID orgId = spec.orgId();
        UUID appId = spec.appId();
        UUID userId = spec.userId();

        // Resolve the chain from the most-specific parent and reject any spec that contradicts it, then
        // copy the validated chain onto the key — the resolver reads these ids directly, never re-deriving.
        if (userId != null) {
            User user = requireUser(userId);
            if (appId != null && !appId.equals(user.getAppId())) {
                throw chainViolation("key app_id " + appId + " ≠ user " + userId + "'s app_id " + user.getAppId());
            }
            if (orgId != null && !orgId.equals(user.getOrgId())) {
                throw chainViolation("key org_id " + orgId + " ≠ user " + userId + "'s org_id " + user.getOrgId());
            }
            appId = user.getAppId();
            orgId = user.getOrgId();
        } else if (appId != null) {
            App app = requireApp(appId);
            if (orgId != null && !orgId.equals(app.getOrgId())) {
                throw chainViolation("key org_id " + orgId + " ≠ app " + appId + "'s org_id " + app.getOrgId());
            }
            orgId = app.getOrgId();
        } else if (orgId != null) {
            requireOrg(orgId);
        }
        // else: fully standalone key (all parents null) — valid; that scope simply doesn't apply.

        ApiKeyFactory.GeneratedKey gen = keyFactory.newKey();
        ApiKey key = new ApiKey(gen.keyHash(), gen.keyPrefix());
        key.setLabel(spec.label());
        key.setUserId(userId);
        key.setAppId(appId);
        key.setOrgId(orgId);
        LimitSpec o = orNone(spec.overrides());
        key.setRpmLimit(o.rpm());
        key.setTpmLimit(o.tpm());
        key.setMaxBudget(o.budget());
        key.setConcurrencyLimit(o.concurrency());
        key.setAllowedModels(spec.allowedModels());
        key.setModelLimits(spec.modelLimits());
        key.setExpiresAt(spec.expiresAt());
        apiKeys.save(key);
        auditor.record("key.issue", "API_KEY", key.getId(), detail("label", spec.label(),
                "key_prefix", gen.keyPrefix(), "org_id", str(orgId), "app_id", str(appId),
                "user_id", str(userId)));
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
     * {@code label}, and sets the old key's {@code expires_at = now + grace} — both keys work during the
     * grace window, then the old one expires. The new raw key is returned <b>once</b> (the standard
     * issuance contract). Only ACTIVE keys rotate: REVOKED (terminal) and SUSPENDED → 409, consistent
     * with the status model.
     *
     * <p>Accepted precision: the old key's death at grace-end is TTL-bounded like all expiry — a bundle
     * cached just before the deadline stays usable for up to the cache TTL (~L2 60s). The expiry-set
     * itself is pushed immediately via the single-sha invalidation ({@code expires_at} is a cached field).
     */
    @Transactional
    public IssuedKey rotateKey(UUID keyId, Duration grace) {
        ApiKey old = requireKey(keyId);
        if (old.getStatus() != KeyStatus.ACTIVE) {
            throw AdminException.conflict("cannot rotate a " + old.getStatus() + " key");
        }

        ApiKeyFactory.GeneratedKey gen = keyFactory.newKey();
        ApiKey fresh = new ApiKey(gen.keyHash(), gen.keyPrefix());
        fresh.setLabel(old.getLabel());
        fresh.setUserId(old.getUserId());
        fresh.setAppId(old.getAppId());
        fresh.setOrgId(old.getOrgId());
        fresh.setRpmLimit(old.getRpmLimit());
        fresh.setTpmLimit(old.getTpmLimit());
        fresh.setMaxBudget(old.getMaxBudget());
        fresh.setConcurrencyLimit(old.getConcurrencyLimit());
        fresh.setAllowedModels(old.getAllowedModels());
        fresh.setModelLimits(old.getModelLimits());
        apiKeys.save(fresh);

        Instant graceEnd = Instant.now().plus(grace);
        old.setExpiresAt(graceEnd);
        apiKeys.save(old);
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

    /** Revokes a key — terminal (a revoked key can never be reactivated). Idempotent. */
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

    /** Suspends a key — a reversible hold, unlike {@link #revokeKey}. Only an ACTIVE key can be suspended. */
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

    /** Reactivates a suspended key. REVOKED/EXPIRED are terminal — reactivation is refused, so a kill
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

    /** Replaces the key's limit overrides with {@code limits} ({@code null} field = inherit); invalidates it. */
    @Transactional
    public ApiKey updateKeyLimits(UUID keyId, LimitSpec limits) {
        ApiKey key = requireKey(keyId);
        LimitSpec l = orNone(limits);
        key.setRpmLimit(l.rpm());
        key.setTpmLimit(l.tpm());
        key.setMaxBudget(l.budget());
        key.setConcurrencyLimit(l.concurrency());
        // (No budget-window column on the key — the window comes from a parent at enforcement time.)
        apiKeys.save(key);
        invalidateAfterCommit(List.of(key.getKeyHash()));
        auditor.record("key.update_limits", "API_KEY", keyId, limitsDetail(l));
        return key;
    }

    /** Replaces the key's model allow-list + per-model buckets ({@code null} = all models / no buckets). */
    @Transactional
    public ApiKey updateKeyModels(UUID keyId, List<String> allowedModels, Map<String, ModelLimit> modelLimits) {
        ApiKey key = requireKey(keyId);
        key.setAllowedModels(allowedModels);
        key.setModelLimits(modelLimits);
        apiKeys.save(key);
        invalidateAfterCommit(List.of(key.getKeyHash()));
        auditor.record("key.update_models", "API_KEY", keyId, detail("allowed_models", allowedModels,
                "model_limits", modelLimits == null ? null : modelLimits.keySet().stream().sorted().toList()));
        return key;
    }

    // ── invalidation ─────────────────────────────────────────────────────────────

    /**
     * Invalidates the given cached bundles everywhere, <b>after this transaction commits</b>. Inside a
     * transaction the work is deferred via {@link TransactionSynchronization#afterCommit()} — firing early
     * would let a racing resolver re-read the old row post-eviction and re-cache it stale for a full TTL,
     * and a rollback must invalidate nothing. Without an active transaction (plain calls in tests) the
     * write is already committed, so it fires immediately. No-op when Redis is disabled (no invalidator
     * bean): single-instance mode, where the resolver's TTL bounds staleness.
     */
    private void invalidateAfterCommit(List<String> keyHashes) {
        if (invalidator == null || keyHashes.isEmpty()) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    invalidator.invalidateAll(keyHashes);
                }
            });
        } else {
            invalidator.invalidateAll(keyHashes);
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────────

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

    private static Map<String, Object> limitsDetail(LimitSpec l) {
        return detail("rpm", l.rpm(), "tpm", l.tpm(), "budget", l.budget(),
                "concurrency", l.concurrency(), "budget_window", l.budgetWindow());
    }

    private static String str(UUID id) {
        return id == null ? null : id.toString();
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
