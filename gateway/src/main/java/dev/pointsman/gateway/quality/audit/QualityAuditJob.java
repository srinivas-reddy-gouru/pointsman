package dev.pointsman.gateway.quality.audit;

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
 * One AUDIT-lane selection: a served quality-guarded decision chosen for assessment with a fixed probability, decided
 * at serve time - before any outcome exists. The selection is recorded whether or not a label ever arrives, so a
 * sealed audit cohort can tell "selected and labelled" from "selected and lost": a missing label makes the cohort
 * INCOMPLETE rather than silently shrinking it.
 *
 * <p>No content is stored. Status: SELECTED (awaiting a label), ADMITTED (a judge call is in flight), COMPLETED (a
 * label was produced), UNGRADED (the judge abstained or answered malformed), FAILED (the judge failed or timed out,
 * or the job was interrupted by a restart), EXPIRED (no label within the receipt window).
 */
@Entity
@Table(name = "quality_audit_jobs", indexes = {
        @Index(name = "idx_quality_audit_window", columnList = "profile_id, selected_at"),
        @Index(name = "idx_quality_audit_status", columnList = "status, selected_at")})
public class QualityAuditJob {

    public enum Status { SELECTED, ADMITTED, COMPLETED, UNGRADED, FAILED, EXPIRED }

    @Id
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(name = "org_id", nullable = false, updatable = false)
    private UUID orgId;

    @Column(name = "decision_id", nullable = false, updatable = false)
    private String decisionId;

    @Column(name = "profile_id", nullable = false, updatable = false)
    private String profileId;

    @Column(name = "policy_version", updatable = false)
    private Long policyVersion;

    @Column(name = "served_model", nullable = false, updatable = false)
    private String servedModel;

    @Column(name = "inclusion_probability", nullable = false, updatable = false)
    private double inclusionProbability;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status;

    @Column(length = 256)
    private String reason;

    @Column(nullable = false)
    private int attempts;

    /** The registry digest of the row that SERVED this decision, captured at serve time (V59; null = legacy). */
    @Column(name = "served_registry_digest", updatable = false)
    private String servedRegistryDigest;

    /** The evaluation-pipeline digest of the profile that served it, captured at serve time (V59; null = legacy). */
    @Column(name = "serving_pipeline", updatable = false)
    private String servingPipeline;

    @Column(name = "selected_at", nullable = false, updatable = false)
    private Instant selectedAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected QualityAuditJob() {
    }

    public QualityAuditJob(UUID id, UUID orgId, String decisionId, String profileId, Long policyVersion, String servedModel,
                           double inclusionProbability, Instant selectedAt) {
        this(id, orgId, decisionId, profileId, policyVersion, servedModel, inclusionProbability, selectedAt, null, null);
    }

    public QualityAuditJob(UUID id, UUID orgId, String decisionId, String profileId, Long policyVersion, String servedModel,
                           double inclusionProbability, Instant selectedAt, String servedRegistryDigest,
                           String servingPipeline) {
        this.servedRegistryDigest = servedRegistryDigest;
        this.servingPipeline = servingPipeline;
        this.id = id;
        this.orgId = orgId;
        this.decisionId = decisionId;
        this.profileId = profileId;
        this.policyVersion = policyVersion;
        this.servedModel = servedModel;
        this.inclusionProbability = inclusionProbability;
        this.status = Status.SELECTED;
        this.selectedAt = selectedAt;
        this.updatedAt = selectedAt;
    }

    public String getServedRegistryDigest() {
        return servedRegistryDigest;
    }

    public String getServingPipeline() {
        return servingPipeline;
    }

    public void transition(Status next, String reason, Instant at) {
        this.status = next;
        this.reason = reason == null ? null : reason.length() <= 256 ? reason : reason.substring(0, 256);
        this.updatedAt = at;
        if (next == Status.ADMITTED) {
            attempts++;
        }
    }

    public UUID getId() { return id; }
    public UUID getOrgId() { return orgId; }
    public String getDecisionId() { return decisionId; }
    public String getProfileId() { return profileId; }
    public Long getPolicyVersion() { return policyVersion; }
    public String getServedModel() { return servedModel; }
    public double getInclusionProbability() { return inclusionProbability; }
    public Status getStatus() { return status; }
    public String getReason() { return reason; }
    public int getAttempts() { return attempts; }
    public Instant getSelectedAt() { return selectedAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}
