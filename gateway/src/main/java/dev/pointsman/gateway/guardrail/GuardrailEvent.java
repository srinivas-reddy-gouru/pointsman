package dev.pointsman.gateway.guardrail;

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
 * One recorded guardrail decision (block / applied redaction / monitor flag) — the durable evidence
 * trail a compliance review asks for. Written asynchronously by {@link GuardrailEventRecorder} on a
 * configurable fraction of decisions.
 *
 * <p><b>Deliberately content-free:</b> the {@code detail} carries the rule code / match metadata,
 * never the matched substring — this table must not become the PII honeypot the PII guardrail exists
 * to prevent. Column types mirror {@code V5__guardrail_events.sql} so {@code ddl-auto: validate}
 * accepts the Flyway schema.
 */
@Entity
@Table(name = "guardrail_events", indexes = {
        @Index(name = "idx_guardrail_events_occurred", columnList = "occurred_at"),
        @Index(name = "idx_guardrail_events_name", columnList = "guardrail_name, occurred_at")
})
public class GuardrailEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(name = "occurred_at", nullable = false, updatable = false)
    private Instant occurredAt;

    @Column(name = "tenant_id", updatable = false)
    private String tenantId;

    @Column(name = "guardrail_name", nullable = false, updatable = false)
    private String guardrailName;

    @Column(nullable = false, updatable = false)
    private String stage;

    @Column(nullable = false, updatable = false)
    private String action;

    @Column(nullable = false, updatable = false)
    private String mode;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(updatable = false)
    private Map<String, Object> detail;

    protected GuardrailEvent() {
    }

    public GuardrailEvent(String tenantId, String guardrailName, String stage, String action,
                          String mode, Map<String, Object> detail) {
        this.occurredAt = Instant.now();
        this.tenantId = tenantId;
        this.guardrailName = guardrailName;
        this.stage = stage;
        this.action = action;
        this.mode = mode;
        this.detail = detail;
    }

    public UUID getId() { return id; }
    public Instant getOccurredAt() { return occurredAt; }
    public String getTenantId() { return tenantId; }
    public String getGuardrailName() { return guardrailName; }
    public String getStage() { return stage; }
    public String getAction() { return action; }
    public String getMode() { return mode; }
    public Map<String, Object> getDetail() { return detail; }
}
