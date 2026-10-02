package dev.pointsman.gateway.quality.auxiliary;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

/**
 * One auxiliary attempt (judge call, audit, classifier, alternative answer, cascade stage) and what it cost. Correlated
 * to the decision it served so total-cost reports can attribute it; never written to a tenant's usage ledger.
 */
@Entity
@Table(name = "quality_aux_attempts", indexes = {
        @Index(name = "idx_quality_aux_attempts_state", columnList = "state, deadline_at"),
        @Index(name = "idx_quality_aux_attempts_corr", columnList = "correlation")})
public class QualityAuxAttempt {

    public enum Kind { JUDGE, AUDIT, CLASSIFIER, ALTERNATIVE, CASCADE }

    /** RESERVED until settled; SETTLED with an observed cost; UNKNOWN when the cost may exist but was never observed
     *  (kept as exposure); RELEASED when proven never sent (no charge). */
    public enum State { RESERVED, SETTLED, UNKNOWN, RELEASED }

    @Id
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(name = "account_id", nullable = false, updatable = false)
    private String accountId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private Kind kind;

    @Column(nullable = false, updatable = false)
    private String correlation;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private State state;

    @Column(name = "reserved_micros", nullable = false, updatable = false)
    private long reservedMicros;

    @Column(name = "actual_micros")
    private Long actualMicros;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "deadline_at", nullable = false, updatable = false)
    private Instant deadlineAt;

    @Column(name = "settled_at")
    private Instant settledAt;

    @Column(length = 256)
    private String note;

    protected QualityAuxAttempt() {
    }

    public UUID getId() { return id; }
    public String getAccountId() { return accountId; }
    public Kind getKind() { return kind; }
    public String getCorrelation() { return correlation; }
    public State getState() { return state; }
    public long getReservedMicros() { return reservedMicros; }
    public Long getActualMicros() { return actualMicros; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getDeadlineAt() { return deadlineAt; }
    public Instant getSettledAt() { return settledAt; }
    public String getNote() { return note; }
}
