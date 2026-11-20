package dev.pointsman.gateway.quality;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * A registered TRUSTED identity: one API key an administrator has declared to be an application validator for one
 * organization and an explicit list of rubrics. Only a key registered here may submit {@code trusted_validator}
 * or {@code reviewed_gold} assessments, and only for its own organization and its listed rubrics. Every other
 * key may submit {@code voluntary} ratings at most. Deactivation keeps the row (and its past evidence).
 */
@Entity
@Table(name = "quality_validators",
        uniqueConstraints = @UniqueConstraint(name = "uq_quality_validators_key", columnNames = {"org_id", "key_id"}),
        indexes = @Index(name = "idx_quality_validators_key", columnList = "key_id"))
public class QualityValidator {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(name = "org_id", nullable = false, updatable = false)
    private UUID orgId;

    @Column(name = "key_id", nullable = false, updatable = false)
    private UUID keyId;

    @Column(nullable = false)
    private String name;

    /** Comma-separated rubric ids this validator may assess. Never empty. */
    @Column(nullable = false, length = 4096)
    private String rubrics;

    /** Whether this validator may also submit {@code reviewed_gold}. */
    @Column(name = "gold_allowed", nullable = false)
    private boolean goldAllowed;

    @Column(nullable = false)
    private boolean active;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "created_by", nullable = false, updatable = false)
    private String createdBy;

    protected QualityValidator() {
    }

    public QualityValidator(UUID orgId, UUID keyId, String name, List<String> rubrics, boolean goldAllowed,
                            String createdBy) {
        this.orgId = orgId;
        this.keyId = keyId;
        this.name = name;
        this.rubrics = String.join(",", rubrics);
        this.goldAllowed = goldAllowed;
        this.active = true;
        this.createdAt = Instant.now();
        this.createdBy = createdBy;
    }

    public UUID getId() { return id; }
    public UUID getOrgId() { return orgId; }
    public UUID getKeyId() { return keyId; }
    public String getName() { return name; }
    public List<String> getRubrics() { return Arrays.stream(rubrics.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList(); }
    public boolean isGoldAllowed() { return goldAllowed; }
    public boolean isActive() { return active; }
    public Instant getCreatedAt() { return createdAt; }
    public String getCreatedBy() { return createdBy; }

    public void deactivate() {
        this.active = false;
    }

    public boolean mayAssess(String rubricId) {
        return active && getRubrics().contains(rubricId);
    }
}
