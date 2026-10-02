package dev.pointsman.gateway.quality.adjudication;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * A FROZEN evaluation specification, registered (and hashed) before any batch is seen. Everything the verdict
 * depends on is here: the task profile and rubric, the baseline, the candidates, the required subgroups, the
 * absolute threshold, the accepted degradation against the baseline, the severe-error ceiling, the confidence
 * level, the interval method and the sampling design. Changing any of it is a NEW spec and a new epoch; the old
 * epoch and its verdict stay as they were.
 *
 * <p>No field has a default. A production threshold must be declared for the task, not inherited.
 *
 * <h2>v2 (review 07, R3/R4): the cohort and the pipeline are frozen, not described</h2>
 * A v2 spec carries EXACTLY ONE sampling frame: an inline {@link Manifest} of the expected (task, group, models)
 * membership, or a preregistered {@link AuditWindow} that must open after registration. {@code corpus_sha256} is
 * derived by the server from that frame ({@link #derivedCorpus}); a caller may restate it, and a restatement that
 * differs is refused - it is checked, never trusted. The pipeline names everything the gateway controls about how a
 * task reached the model ({@link EvaluationPipeline}). A v1 spec (self-declared corpus hash, no membership) can no
 * longer be registered; stored v1 epochs stay readable and never promote.
 */
public record EvaluationSpec(
        @JsonProperty("schema") String schema,
        @JsonProperty("profile_id") String profileId,
        @JsonProperty("rubric") Rubric rubric,
        @JsonProperty("baseline") ModelRef baseline,
        @JsonProperty("candidates") List<ModelRef> candidates,
        @JsonProperty("groups") List<String> groups,
        @JsonProperty("q_min") Double qMin,
        @JsonProperty("delta") Double delta,
        @JsonProperty("severe_max") Double severeMax,
        @JsonProperty("confidence") Double confidence,
        @JsonProperty("method") String method,
        @JsonProperty("design") String design,
        @JsonProperty("corpus_sha256") String corpusSha256,
        @JsonProperty("evidence_ttl_days") Integer evidenceTtlDays,
        @JsonProperty("scope") Scope scope,
        @JsonProperty("pipeline") Pipeline pipeline,
        @JsonProperty("illustrative") Boolean illustrative,
        @JsonProperty("manifest") Manifest manifest,
        @JsonProperty("audit_window") AuditWindow auditWindow) {

    public static final String SCHEMA = "pointsman.quality-eval-spec/v2";
    /** The pre-repair schema: readable, never registrable, never promotable. */
    public static final String SCHEMA_V1 = "pointsman.quality-eval-spec/v1";
    public static final String METHOD = "clopper-pearson-bonferroni-v1";
    public static final String DESIGN_INDEPENDENT = "independent";

    public record Rubric(@JsonProperty("id") String id, @JsonProperty("version") String version) {
    }

    public record ModelRef(@JsonProperty("model") String model, @JsonProperty("model_version") String modelVersion) {
        public String key() {
            return model + "@" + modelVersion;
        }
    }

    /**
     * Whose traffic the evidence came from. {@code orgs} empty = an operator corpus containing no tenant traffic,
     * usable by any profile. Non-empty = evidence derived from those organizations' traffic, usable only by a
     * profile restricted to a subset of them: there is no implicit cross-tenant pooling.
     */
    public record Scope(@JsonProperty("orgs") List<String> orgs) {
    }

    /**
     * How tasks reached the models during the evaluation. A policy profile may use this epoch only when its own
     * pipeline is the same: evidence gathered with perfect task labels does not certify a pipeline whose task comes
     * from a classifier that can be wrong.
     */
    public record Pipeline(@JsonProperty("task_source") String taskSource,
                           @JsonProperty("classifier") String classifier,
                           @JsonProperty("task_types") List<String> taskTypes,
                           @JsonProperty("baseline_fallbacks") List<String> baselineFallbacks,
                           @JsonProperty("cascade") String cascade) {
    }

    /**
     * The expected membership of an offline evaluation. Every listed task is answered by every spec model unless the
     * task names its own {@code models} subset (model names; each model's expected sample is then explicit). A batch
     * must contain exactly these (task, model) pairs - a failure, a timeout and a missing label are all rows.
     */
    public record Manifest(@JsonProperty("tasks") List<ManifestTask> tasks) {
    }

    public record ManifestTask(@JsonProperty("task_id") String taskId, @JsonProperty("group") String group,
                               @JsonProperty("models") List<String> models) {
    }

    /** A live audit window [from, to), registered before it opens. Its frame is the audit lane's own selections. */
    public record AuditWindow(@JsonProperty("from") String from, @JsonProperty("to") String to) {
        @com.fasterxml.jackson.annotation.JsonIgnore
        public java.time.Instant fromInstant() {
            return java.time.Instant.parse(from);
        }

        @com.fasterxml.jackson.annotation.JsonIgnore
        public java.time.Instant toInstant() {
            return java.time.Instant.parse(to);
        }
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isV2() {
        return SCHEMA.equals(schema);
    }

    /** The models a manifest task expects, as model@version keys. */
    public java.util.List<String> expectedKeys(ManifestTask t) {
        java.util.List<ModelRef> all = new java.util.ArrayList<>();
        all.add(baseline);
        all.addAll(candidates);
        return all.stream().filter(r -> t.models() == null || t.models().contains(r.model())).map(ModelRef::key).toList();
    }

    /** The server's corpus identity for this spec's frame; null when it has none (v1, or neither frame). */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public String derivedCorpus() {
        if (manifest != null) {
            return dev.pointsman.gateway.quality.EvidenceKeys.sha256("manifest/v1",
                    QualityEpochService.canonical(manifest));
        }
        if (auditWindow != null && auditWindow.from() != null && auditWindow.to() != null) {
            return dev.pointsman.gateway.quality.EvidenceKeys.sha256("audit-window/v2", String.valueOf(profileId),
                    auditWindow.from(), auditWindow.to());
        }
        return null;
    }
}
