package io.illg.gateway.routing.bandit;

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
        String arm
) {
    /** Legacy shape (decision_id-correlated; the feedback path still uses it — see TODO(1d)). */
    public PolicyRewardRequest(String decisionId, double reward, long latencyMs,
                               double costUsd, Double qualityScore) {
        this(decisionId, reward, latencyMs, costUsd, qualityScore, null, null, null);
    }
}
