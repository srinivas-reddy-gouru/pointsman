package io.illg.gateway.tenancy;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * One billable data-plane request: the append-only record that budgets, the dashboard, and
 * per-arm bandit reward all roll up from.
 *
 * <p>Stored tenant-and-key denormalised (plain {@code tenant_id} / {@code virtual_key_id} columns,
 * no JPA association) so aggregation queries — "spend this month for tenant X" — scan one table
 * with no joins. The primary key is a {@code BIGINT identity} rather than a UUID because this is a
 * high-volume append stream where a monotonic key keeps inserts and range scans cheap; the
 * control-plane tables ({@link Tenant}, {@link User}, {@link VirtualKey}) use UUIDs because
 * they are low-volume and benefit from non-enumerable ids.
 *
 * <p>The entity and table ship in Week&nbsp;4 (step&nbsp;1, schema). <em>Writing</em> a row on each
 * request is wired in Week&nbsp;4 step&nbsp;5, and budget <em>enforcement</em> against the
 * aggregate is Week&nbsp;5.
 */
@Entity
@Table(name = "usage_events", indexes = {
        @Index(name = "idx_usage_events_tenant_created", columnList = "tenant_id, created_at"),
        @Index(name = "idx_usage_events_virtual_key", columnList = "virtual_key_id")
})
public class UsageEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    // Legacy scope — nullable now: a new identity-path event uses the org/app/user/key columns instead.
    @Column(name = "tenant_id", updatable = false)
    private UUID tenantId;

    @Column(name = "virtual_key_id", updatable = false)
    private UUID virtualKeyId;

    // New identity-chain scope — nullable: a legacy-path event leaves these null. These are what the
    // fail-closed budget oracle (LedgerBudgetOracle) sums over per scope.
    @Column(name = "org_id", updatable = false)
    private UUID orgId;

    @Column(name = "app_id", updatable = false)
    private UUID appId;

    @Column(name = "user_id", updatable = false)
    private UUID userId;

    @Column(name = "api_key_id", updatable = false)
    private UUID apiKeyId;

    @Column(updatable = false)
    private String model;

    @Column(updatable = false)
    private String provider;

    @Column(name = "prompt_tokens", updatable = false)
    private int promptTokens;

    @Column(name = "completion_tokens", updatable = false)
    private int completionTokens;

    @Column(name = "total_tokens", updatable = false)
    private int totalTokens;

    // precision/scale MUST match V2's NUMERIC(18, 6): without them Hibernate's DDL defaults to scale 2,
    // silently rounding sub-cent costs (a $0.0007 per-model spend became $0.00) in ddl-auto-created schemas.
    @Column(name = "cost_usd", updatable = false, precision = 18, scale = 6)
    private BigDecimal costUsd;

    /** Whether this request was served from the semantic cache (no provider spend). */
    @Column(name = "cache_hit", nullable = false, updatable = false)
    private boolean cacheHit;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /** JPA-only no-arg constructor. */
    protected UsageEvent() {
    }

    public UsageEvent(UUID tenantId, UUID virtualKeyId, String model, String provider,
                      int promptTokens, int completionTokens, int totalTokens,
                      BigDecimal costUsd, boolean cacheHit) {
        this.tenantId = tenantId;
        this.virtualKeyId = virtualKeyId;
        this.model = model;
        this.provider = provider;
        this.promptTokens = promptTokens;
        this.completionTokens = completionTokens;
        this.totalTokens = totalTokens;
        this.costUsd = costUsd;
        this.cacheHit = cacheHit;
        this.createdAt = Instant.now();
    }

    /** A new identity-path billable event, scoped by the org/app/user/key chain (legacy ids left null). */
    public UsageEvent(UUID orgId, UUID appId, UUID userId, UUID apiKeyId, String model, String provider,
                      int promptTokens, int completionTokens, int totalTokens,
                      BigDecimal costUsd, boolean cacheHit) {
        this.orgId = orgId;
        this.appId = appId;
        this.userId = userId;
        this.apiKeyId = apiKeyId;
        this.model = model;
        this.provider = provider;
        this.promptTokens = promptTokens;
        this.completionTokens = completionTokens;
        this.totalTokens = totalTokens;
        this.costUsd = costUsd;
        this.cacheHit = cacheHit;
        this.createdAt = Instant.now();
    }

    public Long getId() {
        return id;
    }

    public UUID getOrgId() {
        return orgId;
    }

    public UUID getAppId() {
        return appId;
    }

    public UUID getUserId() {
        return userId;
    }

    public UUID getApiKeyId() {
        return apiKeyId;
    }

    public UUID getTenantId() {
        return tenantId;
    }

    public UUID getVirtualKeyId() {
        return virtualKeyId;
    }

    public String getModel() {
        return model;
    }

    public String getProvider() {
        return provider;
    }

    public int getPromptTokens() {
        return promptTokens;
    }

    public int getCompletionTokens() {
        return completionTokens;
    }

    public int getTotalTokens() {
        return totalTokens;
    }

    public BigDecimal getCostUsd() {
        return costUsd;
    }

    public boolean isCacheHit() {
        return cacheHit;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
