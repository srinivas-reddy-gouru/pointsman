package dev.pointsman.gateway.routing;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/**
 * One row of the R2 propensity log — the (context, action, propensity, reward) tuple OPE needs
 * (docs/project/research/bandit-routing-research.md §R2). Written asynchronously by {@link DecisionLogger} at
 * decision time; the reward columns are filled when the reward flows through the 1d correlation
 * path, joined by {@code decisionId}.
 */
@Entity
@Table(name = "decision_log")
public class DecisionLogEntry {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "decision_id", nullable = false)
    private String decisionId;

    @Column(nullable = false)
    private Instant ts;

    private String tenant;

    @Column(name = "task_type")
    private String taskType;

    @Column(nullable = false)
    private String strategy;

    private String provenance;

    @Column(nullable = false)
    private String action;

    /** JSON array of the candidate arm ids at decision time — what COULD have been chosen. */
    @Column(nullable = false)
    private String candidates;

    /** JSON of what the strategy actually had: since the September 2026 review (F08) the
     *  versioned decision record - ordered candidates, selection multipliers, exploration floor,
     *  sampler version, snapshot id, decision-time feature vector and schema; before it, only
     *  the sampling key. The column is TEXT in Postgres (V8); the length here is for the
     *  H2-backed contexts that build the schema from this entity, where the JPA default of 255
     *  silently refused every v2 record (the writer swallows a failed insert as analytics). */
    @Column(length = 8192)
    private String context;

    /** Null for posterior-provenance rows and for weighted cold-start draws - reconstruct
     *  offline from {@link #posteriors} together with the multipliers in {@link #context}. */
    private Double propensity;

    /** JSON of the decision-time Beta(α,β) per candidate (bandit rows only). */
    @Column(length = 8192)   // a LinTS snapshot (theta + chol per arm) never fit 255 either
    private String posteriors;

    @Column(name = "params_version")
    private Long paramsVersion;

    private Double reward;

    @Column(name = "latency_ms")
    private Long latencyMs;

    @Column(name = "cost_usd")
    private Double costUsd;

    @Column(name = "feedback_score")
    private Double feedbackScore;

    /** F4 (V67): the revision of the caller's feedback operation that set this row; null before revisions were kept,
     *  or never rated. Only a higher revision replaces it (DecisionLogRepository#projectRating). */
    @Column(name = "feedback_revision")
    private Long feedbackRevision;

    /** F4 (V67): {@code rated} or {@code withdrawn} (a tombstone: the score is null and the revision kept); null with
     *  a null revision. */
    @Column(name = "feedback_state")
    private String feedbackState;

    /** F4 (V67): the canonical identity of that operation (sha256), which tells a same-revision retry from a conflict. */
    @Column(name = "feedback_operation")
    private String feedbackOperation;

    @Column(name = "reward_at")
    private Instant rewardAt;

    /** JSON per-component breakdown (R3): WHY the reward was what it was. */
    @Column(name = "reward_components")
    private String rewardComponents;

    /** The arm that ACTUALLY SERVED, filled by the reward update. {@link #action} stays the
     *  sampler's pick (the R2 (action, propensity) pair is the OPE coordinate and is never
     *  rewritten); this differs from it exactly when the fallback ladder re-routed - a
     *  model-rule elimination or a failed attempt - so share-of-traffic reads use served_arm
     *  and sampler-behavior reads use action. Null until a reward lands. */
    @Column(name = "served_arm")
    private String servedArm;

    protected DecisionLogEntry() { }

    public DecisionLogEntry(String decisionId, Instant ts, String tenant, String taskType,
                            String strategy, String provenance, String action, String candidates,
                            String context, Double propensity, String posteriors, Long paramsVersion) {
        this.decisionId = decisionId;
        this.ts = ts;
        this.tenant = tenant;
        this.taskType = taskType;
        this.strategy = strategy;
        this.provenance = provenance;
        this.action = action;
        this.candidates = candidates;
        this.context = context;
        this.propensity = propensity;
        this.posteriors = posteriors;
        this.paramsVersion = paramsVersion;
    }

    public String decisionId() { return decisionId; }
    public String tenant() { return tenant; }
    public String taskType() { return taskType; }
    public String strategy() { return strategy; }
    public String provenance() { return provenance; }
    public String action() { return action; }
    public String candidates() { return candidates; }
    public String context() { return context; }
    public Double propensity() { return propensity; }
    public String posteriors() { return posteriors; }
    public Long paramsVersion() { return paramsVersion; }
    public Double reward() { return reward; }
    public Long latencyMs() { return latencyMs; }
    public Double costUsd() { return costUsd; }
    public Double feedbackScore() { return feedbackScore; }
    public Long feedbackRevision() { return feedbackRevision; }
    public String feedbackState() { return feedbackState; }
    public String feedbackOperation() { return feedbackOperation; }
    public String rewardComponents() { return rewardComponents; }
    public String servedArm() { return servedArm; }
}
