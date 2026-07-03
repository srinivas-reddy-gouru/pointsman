package io.illg.gateway.identity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * An <b>API key</b> authenticates a data-plane ({@code /v1/**}) request and anchors it to the identity
 * chain. Only {@code SHA-256(rawKey)} is stored (see {@link ApiKeyFactory}); the raw value is shown once.
 *
 * <h2>Nullable parents = the four key shapes</h2>
 * {@code user_id}/{@code app_id}/{@code org_id} are plain nullable UUID columns (not JPA associations,
 * matching the legacy denormalised style so the auth hot path resolves the chain by id):
 * <ul>
 *   <li>all three set — a user's key under an app under an org;</li>
 *   <li>only {@code app_id}/{@code org_id} — a service-account key;</li>
 *   <li>only {@code org_id} — an org-level key;</li>
 *   <li>all null — a standalone key (self-host / single-user). A null parent means that scope doesn't apply.</li>
 * </ul>
 *
 * <h2>Optional per-key overrides</h2>
 * {@code rpm_limit}/{@code tpm_limit}/{@code max_budget}/{@code concurrency_limit} are {@code null} =
 * inherit from parents. {@link #modelLimits} (the {@code model_limits} JSONB) carries per-model overrides
 * that bind the {@code (scope=key, model)} bucket; {@link #allowedModels} (the {@code allowed_models}
 * TEXT[]) is an optional allow-list (null/empty = all models).
 */
@Entity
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

    @Column(name = "rpm_limit")
    private Integer rpmLimit;

    @Column(name = "tpm_limit")
    private Integer tpmLimit;

    @Column(name = "max_budget", precision = 18, scale = 6)
    private BigDecimal maxBudget;

    @Column(name = "concurrency_limit")
    private Integer concurrencyLimit;

    /** Per-model overrides, e.g. {@code {"gpt-4":{"rpm":80,"tpm":20000}}}. Native JSONB on Postgres. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "model_limits")
    private Map<String, ModelLimit> modelLimits;

    /** Optional allow-list; null/empty = all models. Native {@code text[]} on Postgres. */
    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "allowed_models")
    private List<String> allowedModels;

    @Column(name = "expires_at")
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "last_used_at")
    private Instant lastUsedAt;

    protected ApiKey() {
    }

    public ApiKey(String keyHash, String keyPrefix) {
        this.keyHash = keyHash;
        this.keyPrefix = keyPrefix;
        this.status = KeyStatus.ACTIVE;
        this.createdAt = Instant.now();
    }

    /** Usable iff ACTIVE and not past {@code expires_at}. Evaluated fresh on every auth (expiry is immediate). */
    public boolean isActive(Instant now) {
        if (status != KeyStatus.ACTIVE) {
            return false;
        }
        return expiresAt == null || expiresAt.isAfter(now);
    }

    /** Whether this key may call {@code model}: an empty/absent allow-list means "all models". */
    public boolean allowsModel(String model) {
        return allowedModels == null || allowedModels.isEmpty() || allowedModels.contains(model);
    }

    public UUID getId() { return id; }
    public String getKeyHash() { return keyHash; }
    public String getKeyPrefix() { return keyPrefix; }
    public String getLabel() { return label; }
    public void setLabel(String label) { this.label = label; }
    public KeyStatus getStatus() { return status; }
    public void setStatus(KeyStatus status) { this.status = status; }
    public UUID getUserId() { return userId; }
    public void setUserId(UUID userId) { this.userId = userId; }
    public UUID getAppId() { return appId; }
    public void setAppId(UUID appId) { this.appId = appId; }
    public UUID getOrgId() { return orgId; }
    public void setOrgId(UUID orgId) { this.orgId = orgId; }
    public Integer getRpmLimit() { return rpmLimit; }
    public void setRpmLimit(Integer rpmLimit) { this.rpmLimit = rpmLimit; }
    public Integer getTpmLimit() { return tpmLimit; }
    public void setTpmLimit(Integer tpmLimit) { this.tpmLimit = tpmLimit; }
    public BigDecimal getMaxBudget() { return maxBudget; }
    public void setMaxBudget(BigDecimal maxBudget) { this.maxBudget = maxBudget; }
    public Integer getConcurrencyLimit() { return concurrencyLimit; }
    public void setConcurrencyLimit(Integer concurrencyLimit) { this.concurrencyLimit = concurrencyLimit; }
    public Map<String, ModelLimit> getModelLimits() { return modelLimits; }
    public void setModelLimits(Map<String, ModelLimit> modelLimits) { this.modelLimits = modelLimits; }
    public List<String> getAllowedModels() { return allowedModels; }
    public void setAllowedModels(List<String> allowedModels) { this.allowedModels = allowedModels; }
    public Instant getExpiresAt() { return expiresAt; }
    public void setExpiresAt(Instant expiresAt) { this.expiresAt = expiresAt; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getLastUsedAt() { return lastUsedAt; }
    public void setLastUsedAt(Instant lastUsedAt) { this.lastUsedAt = lastUsedAt; }
}
