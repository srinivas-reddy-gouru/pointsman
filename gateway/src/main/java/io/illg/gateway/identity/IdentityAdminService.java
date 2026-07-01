package io.illg.gateway.identity;

import io.illg.gateway.tenancy.AdminException;
import io.illg.gateway.tenancy.BudgetReset;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Control-plane CRUD for the four-level identity hierarchy ({@code organizations → apps → users →
 * api_keys}). It enforces <b>D3 chain integrity at write time</b>: the parent chain is validated and then
 * <b>copied onto the row</b>, so {@link IdentityResolver} can do its flat, join-free fetch on the auth hot
 * path (authoritative-on-key) and never has to re-derive the chain. A contradictory spec — e.g. a key
 * whose {@code org_id} ≠ its user's {@code org_id} — is rejected here, never persisted to drift.
 *
 * <p>New in this rebuild; coexists with the legacy {@code AdminService} (Tenant/VirtualKey) until that is
 * deleted at cutover.
 */
@Service
public class IdentityAdminService {

    private final OrganizationRepository organizations;
    private final AppRepository apps;
    private final UserRepository users;
    private final ApiKeyRepository apiKeys;
    private final ApiKeyFactory keyFactory;

    public IdentityAdminService(OrganizationRepository organizations, AppRepository apps,
                                UserRepository users, ApiKeyRepository apiKeys, ApiKeyFactory keyFactory) {
        this.organizations = organizations;
        this.apps = apps;
        this.users = users;
        this.apiKeys = apiKeys;
        this.keyFactory = keyFactory;
    }

    /** Per-level limits for a create call ({@code null} field = no limit at that level). */
    public record LimitSpec(Integer rpm, Integer tpm, BigDecimal budget, Integer concurrency,
                            BudgetReset budgetWindow) {
        public static final LimitSpec NONE = new LimitSpec(null, null, null, null, null);
    }

    /**
     * Everything needed to mint a key. Which parent id is set implies the key's shape (user- / app- / org-
     * level, or fully standalone when all are null); {@link #issueKey} validates + fills in the rest of the
     * chain. {@code overrides} are optional per-key limits; {@code allowedModels}/{@code modelLimits} are
     * the allow-list + per-model buckets.
     */
    public record KeySpec(UUID userId, UUID appId, UUID orgId, LimitSpec overrides,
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
        return organizations.save(org);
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
        return apps.save(app);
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
        return users.save(user);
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
        return new IssuedKey(gen.rawKey(), key);
    }

    @Transactional
    public void revokeKey(UUID keyId) {
        ApiKey key = apiKeys.findById(keyId).orElseThrow(() -> AdminException.notFound("unknown key " + keyId));
        key.setStatus(KeyStatus.REVOKED);
        apiKeys.save(key);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────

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
