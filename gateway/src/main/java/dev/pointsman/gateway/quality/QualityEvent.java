package dev.pointsman.gateway.quality;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;

import java.time.Instant;
import java.util.UUID;

/**
 * One RAW quality assessment as it arrived: append-only, never edited, never deleted by the evidence path.
 * Derived labels ({@link QualityLabels}) are recomputed from these rows, so replay is deterministic and a
 * correction is a new revision, not an overwrite.
 *
 * <p>Identity: {@code (org, source, source_identity, external_id, revision)}. The same identity with the same
 * payload is a duplicate (answered with the stored row); with a different payload it is a conflict (refused).
 * An older revision arriving after a newer one is stored as {@code SUPERSEDED} so its duplicates are
 * recognised, and never wins.
 *
 * <p>No prompt, answer or rubric text is stored: {@code evidence_ref} is an opaque, length-bounded reference
 * the submitter controls. Column types mirror {@code V57__quality_evidence.sql}.
 */
@Entity
@Table(name = "quality_events",
        uniqueConstraints = @UniqueConstraint(name = "uq_quality_events_identity",
                columnNames = {"org_id", "source", "source_identity", "external_id", "revision"}),
        indexes = {
                @Index(name = "idx_quality_events_key", columnList = "org_id, evidence_key"),
                @Index(name = "idx_quality_events_decision", columnList = "org_id, decision_id")
        })
public class QualityEvent {

    /** Ingest-time status. Conflicts between assessments are DERIVED, not stored. */
    public enum Status { OBSERVED, UNKNOWN, SUPERSEDED }

    /** How the decision came to be assessed - the selection mechanism, kept apart from the outcome. */
    public enum Lane { AUDIT, INVESTIGATION, VOLUNTARY, NONE }

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(name = "org_id", nullable = false, updatable = false)
    private UUID orgId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private QualitySource source;

    @Column(name = "source_identity", nullable = false, updatable = false)
    private String sourceIdentity;

    @Column(name = "external_id", nullable = false, updatable = false)
    private String externalId;

    @Column(nullable = false, updatable = false)
    private long revision;

    @Column(name = "decision_id", nullable = false, updatable = false)
    private String decisionId;

    @Column(name = "served_model", nullable = false, updatable = false)
    private String servedModel;

    @Column(name = "profile_id", updatable = false)
    private String profileId;

    @Column(name = "policy_version", updatable = false)
    private Long policyVersion;

    @Column(name = "serving_key", nullable = false, updatable = false)
    private String servingKey;

    @Column(name = "evidence_key", nullable = false, updatable = false)
    private String evidenceKey;

    @Column(name = "rubric_id", nullable = false, updatable = false)
    private String rubricId;

    @Column(name = "rubric_version", nullable = false, updatable = false)
    private String rubricVersion;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private QualityOutcome outcome;

    @Column(nullable = false, updatable = false)
    private boolean severe;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private Status status;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    private Lane lane;

    @Column(name = "inclusion_probability", updatable = false)
    private Double inclusionProbability;

    @Column(name = "evidence_ref", updatable = false, length = 2048)
    private String evidenceRef;

    @Column(name = "payload_hash", nullable = false, updatable = false)
    private String payloadHash;

    @Column(name = "observed_at", nullable = false, updatable = false)
    private Instant observedAt;

    @Column(name = "ingested_at", nullable = false, updatable = false)
    private Instant ingestedAt;

    protected QualityEvent() {
    }

    @SuppressWarnings("java:S107")
    public QualityEvent(UUID orgId, QualitySource source, String sourceIdentity, String externalId, long revision,
                        String decisionId, String servedModel, String profileId, Long policyVersion,
                        String servingKey, String evidenceKey, String rubricId, String rubricVersion,
                        QualityOutcome outcome, boolean severe, Status status, Lane lane,
                        Double inclusionProbability, String evidenceRef, String payloadHash,
                        Instant observedAt, Instant ingestedAt) {
        this.orgId = orgId;
        this.source = source;
        this.sourceIdentity = sourceIdentity;
        this.externalId = externalId;
        this.revision = revision;
        this.decisionId = decisionId;
        this.servedModel = servedModel;
        this.profileId = profileId;
        this.policyVersion = policyVersion;
        this.servingKey = servingKey;
        this.evidenceKey = evidenceKey;
        this.rubricId = rubricId;
        this.rubricVersion = rubricVersion;
        this.outcome = outcome;
        this.severe = severe;
        this.status = status;
        this.lane = lane;
        this.inclusionProbability = inclusionProbability;
        this.evidenceRef = evidenceRef;
        this.payloadHash = payloadHash;
        this.observedAt = observedAt;
        this.ingestedAt = ingestedAt;
    }

    public UUID getId() { return id; }
    public UUID getOrgId() { return orgId; }
    public QualitySource getSource() { return source; }
    public String getSourceIdentity() { return sourceIdentity; }
    public String getExternalId() { return externalId; }
    public long getRevision() { return revision; }
    public String getDecisionId() { return decisionId; }
    public String getServedModel() { return servedModel; }
    public String getProfileId() { return profileId; }
    public Long getPolicyVersion() { return policyVersion; }
    public String getServingKey() { return servingKey; }
    public String getEvidenceKey() { return evidenceKey; }
    public String getRubricId() { return rubricId; }
    public String getRubricVersion() { return rubricVersion; }
    public QualityOutcome getOutcome() { return outcome; }
    public boolean isSevere() { return severe; }
    public Status getStatus() { return status; }
    public Lane getLane() { return lane; }
    public Double getInclusionProbability() { return inclusionProbability; }
    public String getEvidenceRef() { return evidenceRef; }
    public String getPayloadHash() { return payloadHash; }
    public Instant getObservedAt() { return observedAt; }
    public Instant getIngestedAt() { return ingestedAt; }
}
