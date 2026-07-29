package io.illg.gateway.identity;

import io.illg.gateway.tenancy.BudgetReset;
import io.illg.gateway.tenancy.CoreDualWriteListener;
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
 * The team/project layer: {@code apps} sit between an {@link Organization} and its {@code users}/keys.
 * The parent {@code org_id} is a plain nullable UUID column (not a JPA association) — the same
 * denormalised style the legacy {@code VirtualKey} used for {@code tenant_id} — so the auth hot path
 * resolves the chain by id without lazy-loading entity graphs. A null {@code orgId} means the app
 * (and its keys) is org-less; that scope simply doesn't apply.
 */
@Entity
@Table(name = "apps")
@EntityListeners(CoreDualWriteListener.class)   // CORE-3a: dual-write into the tenancy core
public class App {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(name = "org_id")
    private UUID orgId;

    @Column(nullable = false)
    private String name;

    @Column(name = "rpm_limit")
    private Integer rpmLimit;

    @Column(name = "tpm_limit")
    private Integer tpmLimit;

    @Column(name = "max_budget", precision = 18, scale = 6)
    private BigDecimal maxBudget;

    @Enumerated(EnumType.STRING)
    @Column(name = "budget_window")
    private BudgetReset budgetWindow;

    @Column(name = "concurrency_limit")
    private Integer concurrencyLimit;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private AccountStatus status = AccountStatus.ACTIVE;

    /** This level's allow policy (V11) — see {@link Organization#getAllowPolicy()}. */
    @Enumerated(EnumType.STRING)
    @Column(name = "allow_policy", nullable = false)
    private AllowPolicyKind allowPolicy = AllowPolicyKind.INHERIT;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "allowed_models")
    private List<String> allowedModels;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected App() {
    }

    public App(String name, UUID orgId) {
        this.name = name;
        this.orgId = orgId;
        this.createdAt = Instant.now();
        this.updatedAt = this.createdAt;
    }

    @PreUpdate
    void touch() {
        this.updatedAt = Instant.now();
    }

    public UUID getId() { return id; }
    public UUID getOrgId() { return orgId; }
    public void setOrgId(UUID orgId) { this.orgId = orgId; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public Integer getRpmLimit() { return rpmLimit; }
    public void setRpmLimit(Integer rpmLimit) { this.rpmLimit = rpmLimit; }
    public Integer getTpmLimit() { return tpmLimit; }
    public void setTpmLimit(Integer tpmLimit) { this.tpmLimit = tpmLimit; }
    public BigDecimal getMaxBudget() { return maxBudget; }
    public void setMaxBudget(BigDecimal maxBudget) { this.maxBudget = maxBudget; }
    public BudgetReset getBudgetWindow() { return budgetWindow; }
    public void setBudgetWindow(BudgetReset budgetWindow) { this.budgetWindow = budgetWindow; }
    public Integer getConcurrencyLimit() { return concurrencyLimit; }
    public void setConcurrencyLimit(Integer concurrencyLimit) { this.concurrencyLimit = concurrencyLimit; }
    public AccountStatus getStatus() { return status; }
    public void setStatus(AccountStatus status) { this.status = status; }
    public AllowPolicyKind getAllowPolicy() { return allowPolicy; }
    public void setAllowPolicy(AllowPolicyKind allowPolicy) { this.allowPolicy = allowPolicy; }
    public List<String> getAllowedModels() { return allowedModels; }
    public void setAllowedModels(List<String> allowedModels) { this.allowedModels = allowedModels; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
