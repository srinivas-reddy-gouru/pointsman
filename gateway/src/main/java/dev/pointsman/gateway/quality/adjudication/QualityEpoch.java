package dev.pointsman.gateway.quality.adjudication;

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
 * One registered evaluation epoch: a frozen spec, then at most ONE sealed batch and ONE adjudication. Never
 * edited after adjudication and never deleted - a failed epoch stays visible beside the ones that passed.
 *
 * <p>{@code respecifiedAfterLook} records that, when this spec was registered, an earlier epoch of the same profile
 * had already been adjudicated on the same pinned corpus. Re-specifying after seeing results (moving a threshold,
 * dropping a group) is the repeated-look pattern a fixed-sample interval does not cover; such an epoch keeps its
 * verdict for the record but can never support promotion.
 */
@Entity
@Table(name = "quality_epochs",
        uniqueConstraints = @UniqueConstraint(name = "uq_quality_epochs_spec", columnNames = "spec_sha256"),
        indexes = @Index(name = "idx_quality_epochs_profile", columnList = "profile_id, corpus_sha256"))
public class QualityEpoch {

    public enum Status { REGISTERED, ADJUDICATED }

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(nullable = false, updatable = false)
    private UUID id;

    @Column(name = "profile_id", nullable = false, updatable = false)
    private String profileId;

    @Column(nullable = false, updatable = false, length = 4_194_304)
    private String spec;

    @Column(name = "spec_sha256", nullable = false, updatable = false)
    private String specSha256;

    @Column(name = "corpus_sha256", nullable = false, updatable = false)
    private String corpusSha256;

    @Column(nullable = false, updatable = false)
    private boolean illustrative;

    @Column(name = "respecified_after_look", nullable = false, updatable = false)
    private boolean respecifiedAfterLook;

    @Column(name = "prior_looks", nullable = false, updatable = false)
    private int priorLooks;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status;

    @Column(name = "batch_sha256")
    private String batchSha256;

    @Column(length = 4_194_304)
    private String result;

    @Column(name = "result_status")
    private String resultStatus;

    @Column(name = "registered_at", nullable = false, updatable = false)
    private Instant registeredAt;

    @Column(name = "registered_by", nullable = false, updatable = false)
    private String registeredBy;

    @Column(name = "adjudicated_at")
    private Instant adjudicatedAt;

    @Column(name = "adjudicated_by")
    private String adjudicatedBy;

    /**
     * Server-captured at registration, BEFORE any evaluation: each evaluated model@version key mapped to the registry
     * digest of the row that answered for it (canonical JSON). Null on epochs registered before V59: they carry no
     * evaluated identity and never promote.
     */
    @Column(name = "evaluated_identity", updatable = false, length = 65_536)
    private String evaluatedIdentity;

    /**
     * Optimistic lock (review 10, C3; V60): the ONE REGISTERED -> ADJUDICATED transition is a compare-and-set on this
     * column, so two finalizations that both read REGISTERED cannot both commit - the later commit fails instead of
     * overwriting the first verdict.
     */
    @jakarta.persistence.Version
    @Column(name = "version", nullable = false)
    private long version;

    protected QualityEpoch() {
    }

    public QualityEpoch(String profileId, String spec, String specSha256, String corpusSha256, boolean illustrative,
                        boolean respecifiedAfterLook, int priorLooks, String registeredBy, String evaluatedIdentity) {
        this(profileId, spec, specSha256, corpusSha256, illustrative, respecifiedAfterLook, priorLooks, registeredBy);
        this.evaluatedIdentity = evaluatedIdentity;
    }

    public QualityEpoch(String profileId, String spec, String specSha256, String corpusSha256, boolean illustrative,
                        boolean respecifiedAfterLook, int priorLooks, String registeredBy) {
        this.profileId = profileId;
        this.spec = spec;
        this.specSha256 = specSha256;
        this.corpusSha256 = corpusSha256;
        this.illustrative = illustrative;
        this.respecifiedAfterLook = respecifiedAfterLook;
        this.priorLooks = priorLooks;
        this.status = Status.REGISTERED;
        this.registeredAt = Instant.now();
        this.registeredBy = registeredBy;
    }

    /** The one transition: REGISTERED to ADJUDICATED. A second call is a programming error. */
    public void adjudicated(String batchSha256, String result, String resultStatus, String by) {
        if (status != Status.REGISTERED) {
            throw new IllegalStateException("epoch " + id + " was already adjudicated");
        }
        this.status = Status.ADJUDICATED;
        this.batchSha256 = batchSha256;
        this.result = result;
        this.resultStatus = resultStatus;
        this.adjudicatedAt = Instant.now();
        this.adjudicatedBy = by;
    }

    public UUID getId() { return id; }
    public String getProfileId() { return profileId; }
    public String getSpec() { return spec; }
    public String getSpecSha256() { return specSha256; }
    public String getCorpusSha256() { return corpusSha256; }
    public boolean isIllustrative() { return illustrative; }
    public boolean isRespecifiedAfterLook() { return respecifiedAfterLook; }
    public int getPriorLooks() { return priorLooks; }
    public Status getStatus() { return status; }
    public String getBatchSha256() { return batchSha256; }
    public String getResult() { return result; }
    public String getResultStatus() { return resultStatus; }
    public Instant getRegisteredAt() { return registeredAt; }
    public String getRegisteredBy() { return registeredBy; }
    public Instant getAdjudicatedAt() { return adjudicatedAt; }
    public String getAdjudicatedBy() { return adjudicatedBy; }
    public String getEvaluatedIdentity() { return evaluatedIdentity; }
}
