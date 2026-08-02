package io.illg.gateway.identity;

import io.illg.gateway.tenancy.BudgetReset;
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
 * A <b>limit-bearing end user</b> in the identity hierarchy {@code organizations → apps → users →
 * api_keys}. Maps to the {@code users} table (freed by renaming the legacy control-plane account to
 * {@code admin_accounts}). Distinct from {@link io.illg.gateway.tenancy.AdminAccount}: this is a
 * data-plane subject whose limits a key inherits, not a console login.
 *
 * <p>Parents {@code org_id}/{@code app_id} are plain nullable UUID columns (denormalised, like
 * {@link ApiKey}). Limit columns are {@code null} = no limit at this level.
 */
@Entity
@EntityListeners(io.illg.gateway.tenancy.CoreDualWriteListener.class)   // limits arc: dual-write limit columns into limit_rules
@Table(name = "users")
public class User {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(name = "org_id")
    private UUID orgId;

    @Column(name = "app_id")
    private UUID appId;

    @Column
    private String email;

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

    protected User() {
    }

    public User(String email, UUID orgId, UUID appId) {
        this.email = email;
        this.orgId = orgId;
        this.appId = appId;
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
    public UUID getAppId() { return appId; }
    public void setAppId(UUID appId) { this.appId = appId; }
    public String getEmail() { return email; }
    public void setEmail(String email) { this.email = email; }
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
