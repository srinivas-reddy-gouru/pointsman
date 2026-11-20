package dev.pointsman.gateway.tenancy;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * One committed control-plane mutation: who ({@code actor}) did what ({@code action}) to which target,
 * when. Written by {@link AdminAuditor} in the <b>same transaction</b> as the mutation — audit integrity
 * means mutation-and-record are atomic (deliberately the opposite of the invalidator's after-commit
 * timing and the usage writer's async timing: a rollback must leave no audit row).
 *
 * <p>Column types mirror {@code V3__admin_audit.sql} exactly ({@code timestamptz} via the configured
 * {@code preferred_instant_jdbc_type}, {@code jsonb} via {@link SqlTypes#JSON}) so
 * {@code ddl-auto: validate} accepts the Flyway schema.
 */
@Entity
@Table(name = "admin_audit_events", indexes = {
        @Index(name = "idx_admin_audit_occurred", columnList = "occurred_at"),
        @Index(name = "idx_admin_audit_target", columnList = "target_type, target_id")
})
public class AdminAuditEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(name = "occurred_at", nullable = false, updatable = false)
    private Instant occurredAt;

    /** The authenticated admin's username; {@code "system"} when no authentication is present. */
    @Column(nullable = false, updatable = false)
    private String actor;

    /** Dotted verb, e.g. {@code key.issue}, {@code org.suspend}, {@code account.update}. */
    @Column(nullable = false, updatable = false)
    private String action;

    @Column(name = "target_type", nullable = false, updatable = false)
    private String targetType;

    @Column(name = "target_id", updatable = false)
    private String targetId;

    /** Action-specific context (a name, a label, the new limits) — small, never secrets. */
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(updatable = false)
    private Map<String, Object> detail;

    protected AdminAuditEvent() {
    }

    public AdminAuditEvent(String actor, String action, String targetType, String targetId,
                           Map<String, Object> detail) {
        this.occurredAt = Instant.now();
        this.actor = actor;
        this.action = action;
        this.targetType = targetType;
        this.targetId = targetId;
        this.detail = detail;
    }

    public UUID getId() { return id; }
    public Instant getOccurredAt() { return occurredAt; }
    public String getActor() { return actor; }
    public String getAction() { return action; }
    public String getTargetType() { return targetType; }
    public String getTargetId() { return targetId; }
    public Map<String, Object> getDetail() { return detail; }
}
