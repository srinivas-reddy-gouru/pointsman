package io.illg.gateway.routing.bandit;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/** Wire DTO sent to {@code POST /policy/decide}. */
public record PolicyDecideRequest(
        String tenant,
        @JsonProperty("task_type") String taskType,
        List<String> candidates
) {}
