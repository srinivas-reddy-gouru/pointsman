package io.illg.gateway.routing.bandit;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.Map;

/** Wire DTO received from {@code POST /policy/decide}. */
public record PolicyDecideResponse(
        @JsonProperty("decision_id") String decisionId,
        String choice,
        Map<String, Double> probabilities,
        boolean exploration
) {}
