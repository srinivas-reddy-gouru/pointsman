package dev.pointsman.gateway.routing.bandit;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Wire DTO sent to {@code POST /policy/reward}. */
public record PolicyRewardRequest(
        @JsonProperty("decision_id") String decisionId,
        double reward,
        @JsonProperty("latency_ms") long latencyMs,
        @JsonProperty("cost_usd") double costUsd,
        @JsonProperty("quality_score") Double qualityScore,
        // WP3 1b — self-describing attribution: the gateway decided in-process, so the reward
        // names the (tenant, taskType, arm) it belongs to; no server-side pending map involved.
        String tenant,
        @JsonProperty("task_type") String taskType,
        String arm,
        // WP3 1c — the reward's ORIGIN: "posterior" (learned decision) vs "uniform_prior"
        // (blind/cold decision). Recorded by the learner so blind-period data stays
        // distinguishable/excludable forever, even though today it updates the same way.
        @JsonProperty("decision_provenance") String decisionProvenance,
        // How many OBSERVATIONS this event is worth to the learner. Most signals compose into
        // ONE reward at request time; a signal that arrives too late to be composed (an explicit
        // rating, a judge score) travels as its own event carrying the weight it would have had
        // in the composition - otherwise a configured weight silently does nothing on the live
        // path. 1.0 = an ordinary event.
        @JsonProperty("weight") double weight,
        // R5: raw ln(prompt tokens) so the learner can build the LinTS feature vector for this
        // reward (normalized learner-side; null → LinTS state simply doesn't update).
        @JsonProperty("log_prompt_length") Double logPromptLength
) {
    /** Pre-R5 shape (no LinTS context). */
    public PolicyRewardRequest(String decisionId, double reward, long latencyMs, double costUsd,
                               Double qualityScore, String tenant, String taskType, String arm,
                               String decisionProvenance) {
        this(decisionId, reward, latencyMs, costUsd, qualityScore, tenant, taskType, arm,
                decisionProvenance, 1.0, null);
    }

    /** Legacy shape (decision_id-correlated; the feedback path still uses it — see TODO(1d)). */
    public PolicyRewardRequest(String decisionId, double reward, long latencyMs,
                               double costUsd, Double qualityScore) {
        this(decisionId, reward, latencyMs, costUsd, qualityScore, null, null, null, null);
    }
}
