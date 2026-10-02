package dev.pointsman.gateway.quality.policy;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * One immutable version of the quality policy. Exactly one row is ACTIVE (a partial unique index in Postgres,
 * the service's optimistic check everywhere); every earlier version stays readable forever. A rollback is a NEW
 * version whose document came from an old one - never a reactivation that could revive expired evidence.
 */
@Entity
@Table(name = "quality_policy_versions", indexes = @Index(name = "idx_quality_policy_status", columnList = "status"))
public class QualityPolicyVersion {

    public enum Status { ACTIVE, SUPERSEDED }

    @Id
    @Column(nullable = false, updatable = false)
    private long version;

    @Column(nullable = false, updatable = false, length = 1_048_576)
    private String document;

    @Column(name = "document_sha256", nullable = false, updatable = false)
    private String documentSha256;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status;

    @Column(name = "expires_at", nullable = false, updatable = false)
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "created_by", nullable = false, updatable = false)
    private String createdBy;

    @Column(nullable = false, updatable = false, length = 1024)
    private String reason;

    @Column(name = "rollback_of", updatable = false)
    private Long rollbackOf;

    protected QualityPolicyVersion() {
    }

    public QualityPolicyVersion(long version, String document, String documentSha256, Instant expiresAt,
                                String createdBy, String reason, Long rollbackOf) {
        this.version = version;
        this.document = document;
        this.documentSha256 = documentSha256;
        this.status = Status.ACTIVE;
        this.expiresAt = expiresAt;
        this.createdAt = Instant.now();
        this.createdBy = createdBy;
        this.reason = reason;
        this.rollbackOf = rollbackOf;
    }

    public long getVersion() { return version; }
    public String getDocument() { return document; }
    public String getDocumentSha256() { return documentSha256; }
    public Status getStatus() { return status; }
    public Instant getExpiresAt() { return expiresAt; }
    public Instant getCreatedAt() { return createdAt; }
    public String getCreatedBy() { return createdBy; }
    public String getReason() { return reason; }
    public Long getRollbackOf() { return rollbackOf; }

    public void supersede() {
        this.status = Status.SUPERSEDED;
    }
}
