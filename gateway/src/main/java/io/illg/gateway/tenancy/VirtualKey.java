package io.illg.gateway.tenancy;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * A <b>virtual key</b> authenticates data-plane traffic ({@code /v1/**}) and carries the per-key
 * scope that the gateway enforces on every request issued with it.
 *
 * <h2>How the secret is stored</h2>
 * The raw key is shown to the operator <em>exactly once</em>, at issuance, in the form
 * {@code sk-illg-<32 hex>}. The gateway never stores the raw value. Instead it keeps:
 * <ul>
 *   <li>{@link #getKeyHash() key_hash} — the SHA-256 of the raw key. The {@code VirtualKeyAuthFilter}
 *       (Week&nbsp;4 step&nbsp;3) hashes the presented bearer token the same way and looks the row up by
 *       this column, so a database leak never exposes a usable key. SHA-256 (not bcrypt) is correct
 *       here because the key is 128-bit random — there is nothing to brute-force — and the lookup is
 *       on the request hot path.</li>
 *   <li>{@link #getKeyPrefix() key_prefix} — the first 8 hex characters of the raw key, kept in the
 *       clear purely for display ({@code sk-illg-ab12cd34…}) so an operator can recognise a key in a
 *       list or audit log without ever seeing the secret again.</li>
 * </ul>
 *
 * <h2>Per-key scope (the Week&nbsp;4 "rich scopes" decision)</h2>
 * Each key carries its own limits rather than inheriting tenant-wide defaults:
 * <ul>
 *   <li>{@link #getAllowedModels() allowed_models} — model patterns this key may call. <b>Empty means
 *       "all models"</b>. Enforced immediately after authentication (Week&nbsp;4 step&nbsp;4).</li>
 *   <li>{@link #getBudgetUsd() budget_usd} — spend cap per {@link #getBudgetReset() budget_reset}
 *       window; {@code null} means unlimited.</li>
 *   <li>{@link #getRateLimitRpm() rate_limit_rpm} — requests-per-minute cap; {@code null} means unlimited.</li>
 * </ul>
 * The budget and RPM fields are <em>recorded</em> in Week&nbsp;4; their <em>enforcement</em>
 * (402 / 429 responses) lands in Week&nbsp;5.
 *
 * <h2>Lifecycle</h2>
 * A key is usable iff it is {@link #isActive(Instant) active}: not {@link #isRevoked() revoked} and
 * not past its {@link #getExpiresAt() expires_at}. Revocation is a soft flag (the row is retained so
 * usage history and audit references stay intact).
 *
 * <p>The owning tenant is stored as a plain {@code tenant_id} column rather than a JPA
 * {@code @ManyToOne} association: authentication reads exactly one row by {@code key_hash} on the hot
 * path and needs only the tenant's id (the cache namespace), not the whole {@link Tenant}.
 */
@Entity
@Table(name = "virtual_keys", indexes = {
        @Index(name = "idx_virtual_keys_key_hash", columnList = "key_hash", unique = true),
        @Index(name = "idx_virtual_keys_tenant_id", columnList = "tenant_id")
})
public class VirtualKey {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(name = "tenant_id", nullable = false, updatable = false)
    private UUID tenantId;

    @Column(name = "key_hash", nullable = false, unique = true, updatable = false)
    private String keyHash;

    @Column(name = "key_prefix", nullable = false, updatable = false)
    private String keyPrefix;

    /** Optional human label, e.g. {@code "production-backend"}. */
    @Column
    private String label;

    /**
     * Model patterns this key is permitted to call. Empty = no restriction (all models allowed).
     * Stored in a {@code virtual_key_allowed_models} child table.
     */
    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "virtual_key_allowed_models",
            joinColumns = @JoinColumn(name = "virtual_key_id"))
    @Column(name = "model")
    private List<String> allowedModels = new ArrayList<>();

    /** Spend cap in USD per {@link #budgetReset} window; {@code null} = unlimited. */
    @Column(name = "budget_usd")
    private BigDecimal budgetUsd;

    /** How often the budget window restarts. Defaults to {@link BudgetReset#MONTHLY}. */
    @Enumerated(EnumType.STRING)
    @Column(name = "budget_reset", nullable = false)
    private BudgetReset budgetReset = BudgetReset.MONTHLY;

    /** Requests-per-minute cap; {@code null} = unlimited. */
    @Column(name = "rate_limit_rpm")
    private Integer rateLimitRpm;

    /** Tokens-per-minute cap; {@code null} = unlimited. */
    @Column(name = "rate_limit_tpm")
    private Integer rateLimitTpm;

    /** Expiry instant; {@code null} = never expires. */
    @Column(name = "expires_at")
    private Instant expiresAt;

    @Column(nullable = false)
    private boolean revoked;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /** JPA-only no-arg constructor. */
    protected VirtualKey() {
    }

    public VirtualKey(UUID tenantId, String keyHash, String keyPrefix, String label) {
        this.tenantId = tenantId;
        this.keyHash = keyHash;
        this.keyPrefix = keyPrefix;
        this.label = label;
        this.revoked = false;
        this.createdAt = Instant.now();
    }

    /**
     * Whether this key may authenticate a request right now: not revoked and not expired.
     *
     * @param now the reference instant (injected for testability)
     */
    public boolean isActive(Instant now) {
        if (revoked) {
            return false;
        }
        return expiresAt == null || expiresAt.isAfter(now);
    }

    /**
     * Whether this key is permitted to call {@code model}. A key with no allow-list (empty
     * {@link #allowedModels}) may call any model; otherwise the model must be listed exactly.
     */
    public boolean allowsModel(String model) {
        return allowedModels.isEmpty() || allowedModels.contains(model);
    }

    public UUID getId() {
        return id;
    }

    public UUID getTenantId() {
        return tenantId;
    }

    public String getKeyHash() {
        return keyHash;
    }

    public String getKeyPrefix() {
        return keyPrefix;
    }

    public String getLabel() {
        return label;
    }

    public void setLabel(String label) {
        this.label = label;
    }

    public List<String> getAllowedModels() {
        return allowedModels;
    }

    public void setAllowedModels(List<String> allowedModels) {
        this.allowedModels = allowedModels == null ? new ArrayList<>() : new ArrayList<>(allowedModels);
    }

    public BigDecimal getBudgetUsd() {
        return budgetUsd;
    }

    public void setBudgetUsd(BigDecimal budgetUsd) {
        this.budgetUsd = budgetUsd;
    }

    public BudgetReset getBudgetReset() {
        return budgetReset;
    }

    public void setBudgetReset(BudgetReset budgetReset) {
        this.budgetReset = budgetReset == null ? BudgetReset.MONTHLY : budgetReset;
    }

    public Integer getRateLimitRpm() {
        return rateLimitRpm;
    }

    public void setRateLimitRpm(Integer rateLimitRpm) {
        this.rateLimitRpm = rateLimitRpm;
    }

    public Integer getRateLimitTpm() {
        return rateLimitTpm;
    }

    public void setRateLimitTpm(Integer rateLimitTpm) {
        this.rateLimitTpm = rateLimitTpm;
    }

    public Instant getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(Instant expiresAt) {
        this.expiresAt = expiresAt;
    }

    public boolean isRevoked() {
        return revoked;
    }

    public void setRevoked(boolean revoked) {
        this.revoked = revoked;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
