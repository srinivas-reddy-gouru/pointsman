package dev.pointsman.gateway.identity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import dev.pointsman.gateway.core.store.Derivation;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * An <b>API key</b> authenticates a data-plane ({@code /v1/**}) request and anchors it to the identity
 * chain. Only hex {@code HMAC-SHA256(pepper, rawKey)} is stored (see {@link ApiKeyFactory#hash}); the
 * raw value is shown once.
 *
 * <h2>Nullable parents = the four key shapes</h2>
 * {@code user_id}/{@code app_id}/{@code org_id} are plain nullable UUID columns (not JPA associations,
 * matching the legacy denormalised style so the auth hot path resolves the chain by id):
 * <ul>
 *   <li>all three set â a user's key under an app under an org;</li>
 *   <li>only {@code app_id}/{@code org_id} â a service-account key;</li>
 *   <li>only {@code org_id} â an org-level key;</li>
 *   <li>all null â a standalone key (self-host / single-user). A null parent means that scope doesn't apply.</li>
 * </ul>
 *
 * <h2>Optional per-key overrides</h2>
 * {@code concurrency_limit} is {@code null} = inherit from parents; it is the one surviving limit
 * column (a gauge of the present, no rule form). The old {@code rpm_limit}/{@code tpm_limit}/
 * {@code max_budget} columns were dropped in V32 - a configured limit is a {@code limit_rules} row,
 * written by the admin path, and the rules decide admission. {@link #allowedModels} (the {@code allowed_models} TEXT[]) is an optional
 * allow-list (null/empty = all models). (The old {@code model_limits} JSONB was dead schema — never read
 * at enforcement, no write surface — and was dropped in V21; per-model caps return as a designed,
 * clamp-composing feature if wanted.)
 */
@Entity
@EntityListeners(dev.pointsman.gateway.tenancy.CoreDualWriteListener.class)   // limits arc: dual-write limit columns into limit_rules
@Table(name = "api_keys", indexes = {
        @Index(name = "idx_api_keys_org", columnList = "org_id"),
        @Index(name = "idx_api_keys_user", columnList = "user_id"),
        @Index(name = "idx_api_keys_app", columnList = "app_id")
})
public class ApiKey {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(name = "key_hash", nullable = false, unique = true, updatable = false)
    private String keyHash;

    @Column(name = "key_prefix", updatable = false)
    private String keyPrefix;

    /** Operator-facing display name ("prod-backend"); no engine surface. */
    @Column
    private String label;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private KeyStatus status = KeyStatus.ACTIVE;

    @Column(name = "user_id")
    private UUID userId;

    @Column(name = "app_id")
    private UUID appId;

    @Column(name = "org_id")
    private UUID orgId;

    /**
     * V26 - this credential's place in the scope tree. Read on every bundle build:
     * {@code IdentityResolver} carries it on the bundle and resolves the PATH from it
     * ({@code CoreStore.loadCredentialPath}) instead of three loose identifiers
     * (docs/project/design/platform/data-plane-scope.md). (Written as "NOTHING READS IT YET"
     * until Arc D2 made the resolver read it; corrected 2026-09-03.)
     *
     * <p>Set by {@link #deriveScope()} on insert, from the identifiers already on this row, using
     * the SAME method V26's SQL backfill mirrors. Nullable on purpose: a row written by a path
     * that has not been taught to set it must not FAIL, it must be MEASURABLE.
     */
    @Column(name = "scope_id")
    private UUID scopeId;

    @Column(name = "concurrency_limit")
    private Integer concurrencyLimit;

    /** The EXPLICIT set when {@link #allowPolicy}=EXPLICIT (never empty then â REQ-S2-04);
     *  irrelevant under INHERIT. Native {@code text[]} on Postgres. */
    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "allowed_models")
    private List<String> allowedModels;

    /** This level's allow policy (V11): the D-S2-2 backfill made pre-existing non-empty lists
     *  EXPLICIT and everything else INHERIT, preserving the old "empty = all" behavior as policy. */
    @Enumerated(EnumType.STRING)
    @Column(name = "allow_policy", nullable = false)
    private AllowPolicyKind allowPolicy = AllowPolicyKind.INHERIT;

    /** The key's default model for the blank flow (V11) â used iff â E(r) (REQ-S3-07a). */
    @Column(name = "default_model")
    private String defaultModel;

    /** Per-key resolution/lifecycle overrides (V11, nullable = use the global default). */
    @Column(name = "resolution_unknown_model")
    private String resolutionUnknownModel;

    @Column(name = "resolution_on_denied")
    private String resolutionOnDenied;

    /** V65: what a request with NO model gets for this key (route | refuse); null = pointsman.resolution.omitted-model. */
    @Column(name = "resolution_omitted_model")
    private String resolutionOmittedModel;

    public String getResolutionOmittedModel() { return resolutionOmittedModel; }
    public void setResolutionOmittedModel(String resolutionOmittedModel) { this.resolutionOmittedModel = resolutionOmittedModel; }

    @Column(name = "successor_inherits_allowlist")
    private Boolean successorInheritsAllowlist;

    /** Per-key fallback-ladder directives (V12, nullable = global default; slice ② S9). */
    @Column(name = "fallback_mode")
    private String fallbackMode;

    @Column(name = "route_preference")
    private String routePreference;

    @Column(name = "expires_at")
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "last_used_at")
    private Instant lastUsedAt;

    /**
     * V34 - whose this credential is (never WHERE it acts; that is the scope chain above).
     * {@code owner_account_id} is set iff {@code kind == PERSONAL}: the {@code admin_accounts}
     * row this credential's authority is bounded by. Enforced at resolution: the owner is the
     * fourth fail-closed parent ({@code IdentityResolver.ownerOk}) - a PERSONAL key whose account
     * is missing or disabled resolves inactive. (Written as "Nothing enforces it yet" before that
     * slice landed; corrected 2026-09-03.)
     */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private KeyKind kind;

    @Column(name = "owner_account_id")
    private UUID ownerAccountId;

    /** V36 - set on the OLD key when a rotation issues its successor: the rotation window is
     *  {@code rotated_to != null && now < expires_at}, distinct from a user-set expiry (which
     *  must NOT warn - only a rotation has a forgotten deployment to reach). */
    @Column(name = "rotated_to")
    private UUID rotatedTo;

    protected ApiKey() {
    }

    /**
     * The one construction path. The kind-owner pairing is UNREPRESENTABLE wrong:
     * <ul>
     *   <li>no kind - refused; every key says whose it is (the message names both kinds);</li>
     *   <li>PERSONAL without an owner - refused; "bounded by its owner" needs an owner;</li>
     *   <li>SERVICE / UNCLASSIFIED with an owner - refused; the owner column means exactly one
     *       thing, and a non-personal key has none.</li>
     * </ul>
     * UNCLASSIFIED is constructible here ONLY because rotation carries the old key's kind
     * forward (a rotation is a new secret for the same contract, and it is not a declaration).
     * The creation doors refuse to DECLARE it - that refusal lives at the wire.
     */
    public ApiKey(String keyHash, String keyPrefix, KeyKind kind, UUID ownerAccountId) {
        if (kind == null) {
            throw new IllegalArgumentException(KeyKind.DECLARE_MESSAGE);
        }
        if (kind == KeyKind.PERSONAL && ownerAccountId == null) {
            throw new IllegalArgumentException(
                    "a personal key is bounded by its owner's account - it cannot exist without one");
        }
        if (kind != KeyKind.PERSONAL && ownerAccountId != null) {
            throw new IllegalArgumentException("only a personal key has an owner - a " + kind
                    + " key belongs to its scope, not to a person");
        }
        this.keyHash = keyHash;
        this.keyPrefix = keyPrefix;
        this.kind = kind;
        this.ownerAccountId = ownerAccountId;
        this.status = KeyStatus.ACTIVE;
        this.createdAt = Instant.now();
    }

    /**
     * Classification is settle-once. A DECLARED kind is immutable - to change whose a credential
     * is, reissue it (the same locked-shape steer as the rules door). UNCLASSIFIED - the
     * migration's "nobody was asked" - may be resolved exactly once, either way: to PERSONAL by
     * naming the owner (a tightening), or to SERVICE (what handing an integration to a team is
     * for). The kind-owner pairing rules are the constructor's, verbatim.
     */
    public void classify(KeyKind declared, UUID owner) {
        if (this.kind != KeyKind.UNCLASSIFIED) {
            throw new IllegalStateException("this key's kind was declared " + this.kind
                    + " at creation and is immutable - to change whose a credential is, reissue it");
        }
        if (declared == null || declared == KeyKind.UNCLASSIFIED) {
            throw new IllegalArgumentException(
                    "unclassified records that nobody was asked - it cannot be declared; " + KeyKind.DECLARE_MESSAGE);
        }
        if (declared == KeyKind.PERSONAL && owner == null) {
            throw new IllegalArgumentException(
                    "resolving to personal means naming the account this key is bounded by");
        }
        if (declared == KeyKind.SERVICE && owner != null) {
            throw new IllegalArgumentException(
                    "a service key has no owner - naming one while declaring service is a contradiction");
        }
        this.kind = declared;
        this.ownerAccountId = owner;
    }

    /**
     * The Java half of V26's twin-source derivation, applied at the one moment every writer of
     * this table passes through - so a key created at runtime gets the identifier the backfill
     * would have given it, and coverage is a property of the system rather than an accident of
     * which service happened to be taught.
     *
     * <p>{@code @PrePersist} rather than {@code @PostPersist} deliberately: this sets a column on
     * the row being inserted, so it must run BEFORE the insert. Unlike CORE-3a's cross-table
     * projection it touches nothing outside this row, so that slice's commit-time flush hazard
     * does not apply here.
     */
    @PrePersist
    void deriveScope() {
        if (scopeId == null) {
            scopeId = Derivation.credentialScopeId(appId, orgId);
        }
    }

    /** Usable iff ACTIVE and not past {@code expires_at}. Evaluated here on a cache MISS (the bundle
     *  build); the cached bundle carries {@code expires_at} and the filter re-judges it against the
     *  clock on every authentication (G09), so expiry is immediate whether or not the bundle was
     *  warm. Until the September 2026 review this comment claimed "fresh on every auth" while the
     *  cached path read a boolean frozen at build time. */
    public boolean isActive(Instant now) {
        if (status != KeyStatus.ACTIVE) {
            return false;
        }
        return expiresAt == null || expiresAt.isAfter(now);
    }

    public UUID getId() { return id; }
    public String getKeyHash() { return keyHash; }
    public String getKeyPrefix() { return keyPrefix; }
    public String getLabel() { return label; }
    public void setLabel(String label) { this.label = label; }
    public KeyStatus getStatus() { return status; }
    public void setStatus(KeyStatus status) { this.status = status; }
    public UUID getRotatedTo() { return rotatedTo; }
    public void setRotatedTo(UUID rotatedTo) { this.rotatedTo = rotatedTo; }
    public KeyKind getKind() { return kind; }
    public UUID getOwnerAccountId() { return ownerAccountId; }   // mutated only via classify()
    public UUID getUserId() { return userId; }
    public void setUserId(UUID userId) { this.userId = userId; }
    public UUID getAppId() { return appId; }
    public void setAppId(UUID appId) { this.appId = appId; }
    public UUID getOrgId() { return orgId; }
    public UUID getScopeId() { return scopeId; }
    /** The key-door slice: an explicitly declared tree home. Null keeps {@link #deriveScope}'s
     *  chain mirror at persist - the setter never bypasses validation, which lives at the one
     *  door that calls it ({@code IdentityAdminService.issueKey}). */
    public void setScopeId(UUID scopeId) { this.scopeId = scopeId; }
    public void setOrgId(UUID orgId) { this.orgId = orgId; }
    public Integer getConcurrencyLimit() { return concurrencyLimit; }
    public void setConcurrencyLimit(Integer concurrencyLimit) { this.concurrencyLimit = concurrencyLimit; }
    public List<String> getAllowedModels() { return allowedModels; }
    public void setAllowedModels(List<String> allowedModels) { this.allowedModels = allowedModels; }
    public AllowPolicyKind getAllowPolicy() { return allowPolicy; }
    public void setAllowPolicy(AllowPolicyKind allowPolicy) { this.allowPolicy = allowPolicy; }
    public String getDefaultModel() { return defaultModel; }
    public void setDefaultModel(String defaultModel) { this.defaultModel = defaultModel; }
    public String getResolutionUnknownModel() { return resolutionUnknownModel; }
    public void setResolutionUnknownModel(String v) { this.resolutionUnknownModel = v; }
    public String getResolutionOnDenied() { return resolutionOnDenied; }
    public void setResolutionOnDenied(String v) { this.resolutionOnDenied = v; }
    public String getFallbackMode() { return fallbackMode; }
    public void setFallbackMode(String v) { this.fallbackMode = v; }
    public String getRoutePreference() { return routePreference; }
    public void setRoutePreference(String v) { this.routePreference = v; }
    public Boolean getSuccessorInheritsAllowlist() { return successorInheritsAllowlist; }
    public void setSuccessorInheritsAllowlist(Boolean v) { this.successorInheritsAllowlist = v; }
    public Instant getExpiresAt() { return expiresAt; }
    public void setExpiresAt(Instant expiresAt) { this.expiresAt = expiresAt; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getLastUsedAt() { return lastUsedAt; }
    public void setLastUsedAt(Instant lastUsedAt) { this.lastUsedAt = lastUsedAt; }
}
