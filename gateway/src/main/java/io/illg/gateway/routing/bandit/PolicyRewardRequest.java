package io.illg.gateway.routing.bandit;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Wire DTO sent to {@code POST /policy/reward}. */
public record PolicyRewardRequest(
        @JsonProperty("decision_id") String decisionId,
        double reward,
        @JsonProperty("latency_ms") long latencyMs,
        @JsonProperty("cost_usd") double costUsd,
        @JsonProperty("quality_score") Double qualityScore
) {}
