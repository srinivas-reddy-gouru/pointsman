package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * Body for {@code POST /v1/feedback}.
 *
 * <p>{@code rating} must be exactly {@code 1} (positive) or {@code -1} (negative).
 * The controller rejects {@code 0} explicitly — the {@code @Min}/{@code @Max} annotations
 * cover out-of-range values; the zero case is caught in the handler.
 */
public record FeedbackRequest(
        @NotBlank
        @JsonProperty("decision_id")
        String decisionId,

        @NotNull
        @Min(-1)
        @Max(1)
        Integer rating,

        /** Caller-owned sequence per decision: retries reuse it; edits increment it. */
        @Min(0)
        @Max(9007199254740991L)
        Long revision
) {
    public FeedbackRequest(String decisionId, Integer rating) { this(decisionId, rating, null); }
}
