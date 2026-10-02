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
        @JsonProperty("illustrative") Boolean illustrative) {

    public static final String SCHEMA = "pointsman.quality-eval-spec/v1";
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
                           @JsonProperty("classifier") String classifier) {
    }
}
