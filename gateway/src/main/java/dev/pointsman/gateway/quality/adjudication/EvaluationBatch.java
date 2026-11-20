package dev.pointsman.gateway.quality.adjudication;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/**
 * A SEALED batch of labelled outcomes for one registered epoch. Every row is one task answered by one model and
 * judged once under the spec's rubric. {@code outcome = missing} is a selected row whose label never arrived: it
 * makes the cell INCOMPLETE rather than disappearing. {@code cluster} declares correlation (a session, a shared
 * document); the first release does not support clustered designs and refuses them rather than counting
 * correlated rows as independent.
 */
public record EvaluationBatch(
        @JsonProperty("schema") String schema,
        @JsonProperty("corpus_sha256") String corpusSha256,
        @JsonProperty("declared_rows") Integer declaredRows,
        @JsonProperty("rows") List<Row> rows) {

    /** v2 batches carry rows only: membership is proven against the spec's manifest, so a restated row count or
     *  corpus hash adds nothing a caller could not also get wrong. v1 fields are still parsed (and ignored). */
    public static final String SCHEMA = "pointsman.quality-eval-batch/v2";

    public record Row(@JsonProperty("task_id") String taskId,
                      @JsonProperty("group") String group,
                      @JsonProperty("model") String model,
                      @JsonProperty("model_version") String modelVersion,
                      @JsonProperty("outcome") String outcome,
                      @JsonProperty("severe") Boolean severe,
                      @JsonProperty("cluster") String cluster,
                      @JsonProperty("latency_ms") @com.fasterxml.jackson.annotation.JsonInclude(
                              com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Double latencyMs) {

        /** A row without a latency observation (required only when the spec declares a latency gate). */
        public Row(String taskId, String group, String model, String modelVersion, String outcome, Boolean severe,
                   String cluster) {
            this(taskId, group, model, modelVersion, outcome, severe, cluster, null);
        }
    }
}
