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
 * One PHYSICAL provider send (V52), retries included - the evidence {@link UsageEvent} cannot carry,
 * because a usage row is one per client request while a request can send several times.
 *
 * <p>Insert-only: a dispatch is journaled as an intent before the send and replayed to Postgres once
 * its outcome is known, so every column is {@code updatable = false}. Tokens and cost are
 * {@code null} when unknown and never zero for an {@link Outcome#UNKNOWN} send; V52 enforces that.
 *
 * <p>The no-argument constructor serves JPA and the journal's field-based JSON mapping.
 */
@Entity
@Table(name = "provider_dispatches", indexes = {
        @Index(name = "idx_provider_dispatches_dispatch_id", columnList = "dispatch_id", unique = true),
        @Index(name = "idx_provider_dispatches_request_sequence", columnList = "request_id, sequence_no", unique = true),
        @Index(name = "idx_provider_dispatches_dispatched_at", columnList = "dispatched_at")
})
public class ProviderDispatch {

    /** What is known about the send. See V52 for the exact meaning of each. */
    public enum Outcome {
        OBSERVED, ESTIMATED, ERROR_RESPONSE, UNKNOWN,
        /** V53: proven not to have left the gateway (a typed connect-phase failure). No response, no usage, and never
         *  billable exposure, live or in recovery. */
        NOT_SENT
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "dispatch_id", nullable = false, updatable = false)
    private UUID dispatchId;

    @Column(name = "request_id", nullable = false, updatable = false)
    private UUID requestId;

    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.SMALLINT)
    @Column(name = "sequence_no", nullable = false, updatable = false)
    private Integer sequenceNo;

    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.SMALLINT)
    @Column(name = "rung_no", nullable = false, updatable = false)
    private Integer rungNo;

    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.SMALLINT)
    @Column(name = "try_no", nullable = false, updatable = false)
    private Integer tryNo;

    @Column(name = "org_id", updatable = false)
    private UUID orgId;

    @Column(name = "app_id", updatable = false)
    private UUID appId;

    @Column(name = "user_id", updatable = false)
    private UUID userId;

    @Column(name = "api_key_id", updatable = false)
    private UUID apiKeyId;

    @Column(nullable = false, updatable = false)
    private String provider;

    @Column(nullable = false, updatable = false)
    private String model;

    @Column(name = "provider_credential_id", updatable = false)
    private UUID providerCredentialId;

    @Column(nullable = false, updatable = false)
    private boolean streaming;

    @Column(name = "dispatched_at", nullable = false, updatable = false)
    private Instant dispatchedAt;

    @Column(name = "finished_at", updatable = false)
    private Instant finishedAt;

    @Column(nullable = false, updatable = false)
    private String outcome;

    @org.hibernate.annotations.JdbcTypeCode(org.hibernate.type.SqlTypes.SMALLINT)
    @Column(name = "http_status", updatable = false)
    private Integer httpStatus;

    @Column(name = "error_class", updatable = false)
    private String errorClass;

    @Column(name = "prompt_tokens", updatable = false)
    private Integer promptTokens;

    @Column(name = "completion_tokens", updatable = false)
    private Integer completionTokens;

    // precision/scale match V52's NUMERIC(18, 6), for the same reason as UsageEvent.costUsd
    @Column(name = "cost_usd", updatable = false, precision = 18, scale = 6)
    private BigDecimal costUsd;

    @Column(name = "usage_provenance", nullable = false, updatable = false)
    private String usageProvenance;

    /** V68 (PF-AO-1): the serving identity the provider reported for this send, sanitized and bounded; null when it
     *  named none, when the send never answered, or when the row predates V68. {@code model} stays the dispatched id. */
    @Column(name = "reported_model", updatable = false)
    private String reportedModel;

    protected ProviderDispatch() { }

    public ProviderDispatch(UUID dispatchId, UUID requestId, int sequenceNo, int rungNo, int tryNo,
                            UUID orgId, UUID appId, UUID userId, UUID apiKeyId,
                            String provider, String model, UUID providerCredentialId, boolean streaming,
                            Instant dispatchedAt, Instant finishedAt, Outcome outcome,
                            Integer httpStatus, String errorClass,
                            Integer promptTokens, Integer completionTokens, BigDecimal costUsd,
                            String usageProvenance) {
        if (outcome == Outcome.UNKNOWN && (promptTokens != null || completionTokens != null || costUsd != null)) {
            throw new IllegalArgumentException("an UNKNOWN dispatch carries no usage: unknown is not zero");
        }
        if (outcome == Outcome.NOT_SENT && (httpStatus != null || promptTokens != null || completionTokens != null
                || costUsd != null)) {
            throw new IllegalArgumentException("a NOT_SENT dispatch never reached the provider: no status, no usage");
        }
        this.dispatchId = dispatchId;
        this.requestId = requestId;
        this.sequenceNo = sequenceNo;
        this.rungNo = rungNo;
        this.tryNo = tryNo;
        this.orgId = orgId;
        this.appId = appId;
        this.userId = userId;
        this.apiKeyId = apiKeyId;
        this.provider = provider;
        this.model = model;
        this.providerCredentialId = providerCredentialId;
        this.streaming = streaming;
        this.dispatchedAt = dispatchedAt;
        this.finishedAt = finishedAt;
        this.outcome = outcome.name();
        this.httpStatus = httpStatus;
        this.errorClass = errorClass;
        this.promptTokens = promptTokens;
        this.completionTokens = completionTokens;
        this.costUsd = costUsd;
        this.usageProvenance = usageProvenance;
    }

    /** The same send with its outcome observed: the only way a settled record is built from an intent. */
    public ProviderDispatch settled(Outcome observed, Integer status, String errorClassName,
                                    Integer prompt, Integer completion, BigDecimal cost,
                                    String provenance, String servedModel) {
        return settled(observed, status, errorClassName, prompt, completion, cost, provenance, servedModel, null);
    }

    /** As {@link #settled(Outcome, Integer, String, Integer, Integer, BigDecimal, String, String)}, with the identity
     *  the provider reported (already sanitized by the native check; bounded again here). */
    public ProviderDispatch settled(Outcome observed, Integer status, String errorClassName,
                                    Integer prompt, Integer completion, BigDecimal cost,
                                    String provenance, String servedModel, String reportedModel) {
        ProviderDispatch settled = new ProviderDispatch(dispatchId, requestId, sequenceNo, rungNo, tryNo, orgId, appId, userId,
                apiKeyId, provider, servedModel != null ? servedModel : model, providerCredentialId, streaming, dispatchedAt,
                Instant.now(), observed, status, errorClassName, prompt, completion, cost, provenance);
        settled.reportedModel = dev.pointsman.gateway.proxy.NativeUsageCapture.sanitizeModelId(reportedModel);
        return settled;
    }

    public Long getId() { return id; }
    public UUID getDispatchId() { return dispatchId; }
    public String getReportedModel() { return reportedModel; }
    public UUID getRequestId() { return requestId; }
    public Integer getSequenceNo() { return sequenceNo; }
    public Integer getRungNo() { return rungNo; }
    public Integer getTryNo() { return tryNo; }
    public UUID getOrgId() { return orgId; }
    public UUID getAppId() { return appId; }
    public UUID getUserId() { return userId; }
    public UUID getApiKeyId() { return apiKeyId; }
    public String getProvider() { return provider; }
    public String getModel() { return model; }
    public UUID getProviderCredentialId() { return providerCredentialId; }
    public boolean isStreaming() { return streaming; }
    public Instant getDispatchedAt() { return dispatchedAt; }
    public Instant getFinishedAt() { return finishedAt; }
    public Outcome getOutcome() { return Outcome.valueOf(outcome); }
    public Integer getHttpStatus() { return httpStatus; }
    public String getErrorClass() { return errorClass; }
    public Integer getPromptTokens() { return promptTokens; }
    public Integer getCompletionTokens() { return completionTokens; }
    public BigDecimal getCostUsd() { return costUsd; }
    public String getUsageProvenance() { return usageProvenance; }
}
