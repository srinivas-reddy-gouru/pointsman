package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;

/**
 * Body for {@code POST /v1/feedback}.
 *
 * <p>{@code rating} must be exactly {@code 1} (positive) or {@code -1} (negative).
 * The controller rejects {@code 0} explicitly — the {@code @Min}/{@code @Max} annotations
 * cover out-of-range values; the zero case is caught in the handler.
 *
 * <p>{@code retract: true} (with a higher {@code revision} and no {@code rating}) WITHDRAWS the decision's rating: the
 * decision returns to the reward it had before it was rated. A rating of -1 is a rating, not a withdrawal.
 */
public record FeedbackRequest(
        @NotBlank
        @JsonProperty("decision_id")
        String decisionId,

        @Min(-1)
        @Max(1)
        Integer rating,

        /** Caller-owned sequence per decision: retries reuse it; edits increment it. */
        @Min(0)
        @Max(9007199254740991L)
        Long revision,

        /** Withdraws the decision's rating (requires no rating). */
        Boolean retract
) {
    public FeedbackRequest(String decisionId, Integer rating) { this(decisionId, rating, null, null); }

    public FeedbackRequest(String decisionId, Integer rating, Long revision) { this(decisionId, rating, revision, null); }

    /** Whether this request withdraws the rating instead of giving one. */
    public boolean retracts() {
        return Boolean.TRUE.equals(retract);
    }
}
