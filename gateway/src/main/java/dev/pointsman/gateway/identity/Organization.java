package dev.pointsman.gateway.identity;

import dev.pointsman.gateway.tenancy.BudgetReset;
import dev.pointsman.gateway.tenancy.CoreDualWriteListener;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityListeners;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The top of the limit hierarchy: {@code organizations → apps → users → api_keys}. An organization owns
 * the limits shared across every app, user, and key beneath it. Its {@code id} also becomes the semantic
 * cache namespace (build-plan invariant #2) — a standalone key with no org falls back to its own key id.
 *
 * <p>Limit columns are nullable ({@code null} = no limit at this level). The {@code BudgetReset} window
 * governs the cost dimension's reset cadence; rpm/tpm windows are fixed by the rate-limit engine.
 */
@Entity
@Table(name = "organizations")
@EntityListeners(CoreDualWriteListener.class)   // CORE-3a: dual-write into the tenancy core
public class Organization {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(nullable = false)
    private String name;

    @Column(name = "concurrency_limit")
    private Integer concurrencyLimit;

    /** V23 (retention-a): operational-data retention for this org's decision_log (capped by the operator
     *  decision-log knob) + budget_rollup (uncapped). {@code null} = gateway default (365). API floor 30,
     *  rejected below — never clamped. usage_events is deliberately NOT governed here (operator-only knob). */
    @Column(name = "retention_days")
    private Integer retentionDays;

    /** V65: the tenant default for a request that names no model; a key's own default_model wins. Null = none. */
    @Column(name = "default_model")
    private String defaultModel;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private AccountStatus status = AccountStatus.ACTIVE;

    /** This level's allow policy (V11): EXPLICIT restricts to {@link #allowedModels}; INHERIT
     *  contributes no restriction (the intersection identity, REQ-S2-02). */
    @Enumerated(EnumType.STRING)
    @Column(name = "allow_policy", nullable = false)
    private AllowPolicyKind allowPolicy = AllowPolicyKind.INHERIT;

    /** The EXPLICIT set (never empty when policy=EXPLICIT — REQ-S2-04, admin-enforced). {@code text[]}. */
    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "allowed_models")
    private List<String> allowedModels;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Organization() {
    }

    public Organization(String name) {
        this.name = name;
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }

    @PreUpdate
    void touch() {
        this.updatedAt = Instant.now();
    }

    public UUID getId() { return id; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public Integer getConcurrencyLimit() { return concurrencyLimit; }
    public void setConcurrencyLimit(Integer concurrencyLimit) { this.concurrencyLimit = concurrencyLimit; }
    public Integer getRetentionDays() { return retentionDays; }
    public String getDefaultModel() { return defaultModel; }
    public void setDefaultModel(String defaultModel) { this.defaultModel = defaultModel; }
    public void setRetentionDays(Integer retentionDays) { this.retentionDays = retentionDays; }
    public AccountStatus getStatus() { return status; }
    public void setStatus(AccountStatus status) { this.status = status; }
    public AllowPolicyKind getAllowPolicy() { return allowPolicy; }
    public void setAllowPolicy(AllowPolicyKind allowPolicy) { this.allowPolicy = allowPolicy; }
    public List<String> getAllowedModels() { return allowedModels; }
    public void setAllowedModels(List<String> allowedModels) { this.allowedModels = allowedModels; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
