package io.illg.gateway.routing.bandit;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

/** Wire DTO sent to {@code POST /policy/decide}. */
public record PolicyDecideRequest(
        String tenant,
        @JsonProperty("task_type") String taskType,
        List<String> candidates,
        Map<String, Double> context
) {}
