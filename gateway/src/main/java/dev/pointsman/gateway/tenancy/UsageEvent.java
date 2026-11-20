package dev.pointsman.gateway.tenancy;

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
 * One billable data-plane request: the append-only record that budgets (the fail-closed
 * {@code LedgerBudgetOracle}), the dashboard, and per-arm bandit reward all roll up from.
 *
 * <p>Stored chain-denormalised (plain {@code org_id}/{@code app_id}/{@code user_id}/{@code api_key_id}
 * columns, no JPA associations) so aggregation queries — "spend this window for scope X" — scan one
 * table with no joins. A null id means that scope doesn't apply to the key (D3 nullable parents). The
 * primary key is a {@code BIGINT identity} rather than a UUID because this is a high-volume append
 * stream where a monotonic key keeps inserts and range scans cheap; the identity tables use UUIDs
 * because they are low-volume and benefit from non-enumerable ids.
 */
@Entity
@Table(name = "usage_events", indexes = {
        @Index(name = "idx_usage_events_api_key_created", columnList = "api_key_id, created_at"),
        @Index(name = "idx_usage_events_user_created", columnList = "user_id, created_at"),
        @Index(name = "idx_usage_events_app_created", columnList = "app_id, created_at"),
        @Index(name = "idx_usage_events_org_created", columnList = "org_id, created_at")
})
public class UsageEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "event_id", nullable = false, updatable = false, unique = true)
    private UUID eventId = UUID.randomUUID();
    public UUID getEventId() { return eventId; }
    void journalIdentity(UUID value) { eventId = value; }

    /** V52: the gateway-minted client request identity; joins this row to provider_dispatches.
     *  Unique where present. NULL on pre-V52 rows and on rows written outside a servlet request. */
    @Column(name = "request_id", updatable = false)
    private UUID requestId;
    public UUID getRequestId() { return requestId; }

    /** V52: the caller's X-Request-ID, for reference only; caller-controlled, never a key. */
    @Column(name = "client_request_id", updatable = false)
    private String clientRequestId;
    public String getClientRequestId() { return clientRequestId; }

    void requestIdentity(UUID requestId, String clientRequestId) {
        this.requestId = requestId;
        this.clientRequestId = clientRequestId;
    }

    // The identity-chain scope — what the fail-closed budget oracle (LedgerBudgetOracle) sums per scope.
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

    /**
     * Which pricing regime computed {@link #costUsd}. NULL on every row written before cache-aware
     * pricing existed, and NEVER BACKFILLED — recomputing a past cost from today's rates would be
     * inventing a number that was never charged. A future reader needs to know which regime a row
     * came from precisely BECAUSE the two disagree on cached traffic.
     */
    @Column(name = "pricing_model_version", updatable = false)
    private Short pricingModelVersion;

    /** Whether this request was served from the semantic cache (no provider spend). */
    @Column(name = "cache_hit", nullable = false, updatable = false)
    private boolean cacheHit;

    /** The OTel trace id of the serving request (V10) — null when tracing was off. "Store nothing
     *  but correlate everything": any spend row deep-links to its trace in the operator's backend. */
    @Column(name = "trace_id", updatable = false)
    private String traceId;

    /** The HTTP status the CLIENT received (SMALLINT; error rate = status >= 400). Backfilled
     *  200 for pre-V14 rows — they were all billable successes. */
    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.SMALLINT)
    @Column(updatable = false)
    private Integer status;

    /** The existing error grammar, most specific first: envelope code → type. NULL on success. */
    @Column(name = "error_type", updatable = false)
    private String errorType;

    /** Receipt → response committed, one uniform measure. NULL on pre-V14 rows (never invented). */
    @Column(name = "latency_ms", updatable = false)
    private Long latencyMs;

    /**
     * The OUTBOUND provider key that served this request (Arc G) — the pool member's stable id,
     * never its {@code credential_ref} and never its label, because an operator renaming an env
     * var or a label must not break correlation across historical rows.
     *
     * <p><b>Not {@link #apiKeyId}.</b> That one is the INBOUND virtual key: who asked. This is
     * which of our own outbound keys paid. Two different secrets, one row, which is exactly why
     * the column is not called {@code credential_id}.
     *
     * <p>NULL on every row written before pools could be attributed, and on traffic through a
     * provider that expresses no addressable credential. Never backfilled: a past row's key is a
     * fact about what happened, and today's pool cannot recover it.
     */
    @Column(name = "provider_credential_id", updatable = false)
    private UUID providerCredentialId;

    /** V48: UPSTREAM (own provider call; cost_usd is spend) | COALESCED (shared a leader's answer;
     *  cost 0; attempt_id is the leader's) | CACHE. See {@code ExecutionResult.Origin}. */
    @Column(nullable = false, updatable = false)
    private String origin = "UPSTREAM";

    /** V48: the provider attempt this row settles; null on cache rows and pre-V48 rows. */
    @Column(name = "attempt_id", updatable = false)
    private UUID attemptId;

    /** V48: OBSERVED | ESTIMATED | UNKNOWN - whether the counts are the provider's or this gateway's. */
    @Column(name = "usage_provenance", nullable = false, updatable = false)
    private String usageProvenance = "OBSERVED";

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /** Slice S3: the reservation this row's settlement settles - journaled with the row, never a column. Null for a
     *  row that settles no manifest reservation (the flag off, a refused or released reservation, a failure row). */
    @jakarta.persistence.Transient
    private SettlementReservation settlement;

    public SettlementReservation getSettlement() { return settlement; }
    void settlement(SettlementReservation value) { settlement = value; }

    /** JPA-only no-arg constructor. */
    /** The regime this build computes under: uncached / cache-read / cache-write priced separately. */
    public static final short PRICING_MODEL_VERSION = 1;

    protected UsageEvent() {
    }

    /** Pre-tracing shape (kept for existing tests/fixtures) — no trace correlation. */
    public UsageEvent(UUID orgId, UUID appId, UUID userId, UUID apiKeyId, String model, String provider,
                      int promptTokens, int completionTokens, int totalTokens,
                      BigDecimal costUsd, boolean cacheHit) {
        this(orgId, appId, userId, apiKeyId, model, provider, promptTokens, completionTokens,
                totalTokens, costUsd, cacheHit, null);
    }

    /** A billable event, scoped by the key's org/app/user/key chain (a null id = scope doesn't apply). */
    public UsageEvent(UUID orgId, UUID appId, UUID userId, UUID apiKeyId, String model, String provider,
                      int promptTokens, int completionTokens, int totalTokens,
                      BigDecimal costUsd, boolean cacheHit, String traceId) {
        this(orgId, appId, userId, apiKeyId, model, provider, promptTokens, completionTokens,
                totalTokens, costUsd, cacheHit, traceId, 200, null, null);
    }

    /**
     * The full Phase-A shape: ONE row per client request, FINAL status. A failure row carries
     * status/errorType/latency with tokens 0 and cost 0 (billed amounts — a failed request
     * billed nothing; ruled). The ladder's per-attempt story lives in traces, never here.
     */
    public UsageEvent(UUID orgId, UUID appId, UUID userId, UUID apiKeyId, String model, String provider,
                      int promptTokens, int completionTokens, int totalTokens,
                      BigDecimal costUsd, boolean cacheHit, String traceId,
                      Integer status, String errorType, Long latencyMs) {
        this(orgId, appId, userId, apiKeyId, model, provider, promptTokens, completionTokens,
                totalTokens, costUsd, cacheHit, traceId, status, errorType, latencyMs, null);
    }

    /** Arc G: the same row, naming the OUTBOUND key that served it. Origin derives from the cache
     *  flag and the counts read as observed; the V48 shape below says both explicitly. */
    public UsageEvent(UUID orgId, UUID appId, UUID userId, UUID apiKeyId, String model, String provider,
                      int promptTokens, int completionTokens, int totalTokens,
                      BigDecimal costUsd, boolean cacheHit, String traceId,
                      Integer status, String errorType, Long latencyMs, UUID providerCredentialId) {
        this(orgId, appId, userId, apiKeyId, model, provider, promptTokens, completionTokens,
                totalTokens, costUsd, cacheHit, traceId, status, errorType, latencyMs, providerCredentialId,
                cacheHit ? "CACHE" : "UPSTREAM", null, "OBSERVED");
    }

    /**
     * The V48 shape (September 2026 review, R1 + R2): the row says what it is a record OF
     * ({@code origin}), which provider attempt it settles ({@code attemptId}) and whether its
     * counts were observed or estimated ({@code usageProvenance}).
     */
    public UsageEvent(UUID orgId, UUID appId, UUID userId, UUID apiKeyId, String model, String provider,
                      int promptTokens, int completionTokens, int totalTokens,
                      BigDecimal costUsd, boolean cacheHit, String traceId,
                      Integer status, String errorType, Long latencyMs, UUID providerCredentialId,
                      String origin, UUID attemptId, String usageProvenance) {
        this.origin = origin;
        this.attemptId = attemptId;
        this.usageProvenance = usageProvenance;
        this.providerCredentialId = providerCredentialId;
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
        this.pricingModelVersion = PRICING_MODEL_VERSION;
        this.cacheHit = cacheHit;
        this.traceId = traceId;
        this.status = status;
        this.errorType = errorType;
        this.latencyMs = latencyMs;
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

    public Short getPricingModelVersion() {
        return pricingModelVersion;
    }

    public String getOrigin() {
        return origin;
    }

    public UUID getAttemptId() {
        return attemptId;
    }

    public String getUsageProvenance() {
        return usageProvenance;
    }

    public boolean isCacheHit() {
        return cacheHit;
    }

    public String getTraceId() {
        return traceId;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Integer getStatus() {
        return status;
    }

    public String getErrorType() {
        return errorType;
    }

    public Long getLatencyMs() {
        return latencyMs;
    }

    public UUID getProviderCredentialId() {
        return providerCredentialId;
    }
}
