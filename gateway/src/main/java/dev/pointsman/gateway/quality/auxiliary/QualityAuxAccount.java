package dev.pointsman.gateway.quality.auxiliary;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * The operator-funded auxiliary account: ONE row, shared by every replica. Every reservation is a single
 * conditional UPDATE against this row ({@link QualityAuxLedger}), so the limits are fleet-wide by construction and
 * a restart cannot reset what was spent, reserved or left unresolved. Never charged to a tenant.
 *
 * <p>Micro-USD throughout ({@code 1_000_000} = 1 USD). {@code unknownMicros} is exposure from attempts whose cost was
 * never observed (timeouts after a send that may have executed): it stays counted - never refunded, never zeroed -
 * until an operator reconciles it.
 */
@Entity
@Table(name = "quality_aux_accounts")
public class QualityAuxAccount {

    @Id
    @Column(name = "account_id", nullable = false, updatable = false)
    private String accountId;

    @Column(name = "calls_used", nullable = false)
    private long callsUsed;

    @Column(name = "spent_micros", nullable = false)
    private long spentMicros;

    @Column(name = "reserved_micros", nullable = false)
    private long reservedMicros;

    @Column(name = "unknown_micros", nullable = false)
    private long unknownMicros;

    @Column(name = "in_flight", nullable = false)
    private int inFlight;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /** V59 (review 07, R2): set when an observed cost exceeded its admitted bound; no attempt is admitted until cleared. */
    @Column(name = "fenced_at")
    private Instant fencedAt;

    @Column(name = "fence_reason")
    private String fenceReason;

    protected QualityAuxAccount() {
    }

    public QualityAuxAccount(String accountId) {
        this.accountId = accountId;
        this.updatedAt = Instant.now();
    }

    public String getAccountId() { return accountId; }
    public long getCallsUsed() { return callsUsed; }
    public long getSpentMicros() { return spentMicros; }
    public long getReservedMicros() { return reservedMicros; }
    public long getUnknownMicros() { return unknownMicros; }
    public int getInFlight() { return inFlight; }
    public Instant getUpdatedAt() { return updatedAt; }
}
