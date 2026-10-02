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

    public static final String SCHEMA = "pointsman.quality-eval-batch/v1";

    public record Row(@JsonProperty("task_id") String taskId,
                      @JsonProperty("group") String group,
                      @JsonProperty("model") String model,
                      @JsonProperty("model_version") String modelVersion,
                      @JsonProperty("outcome") String outcome,
                      @JsonProperty("severe") Boolean severe,
                      @JsonProperty("cluster") String cluster) {
    }
}
