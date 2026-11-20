package dev.pointsman.gateway.quality.adjudication;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;
import java.util.Map;

/**
 * The immutable result of adjudicating one sealed batch against one frozen spec. Every bound used, every count
 * and every reason is recorded; nothing is summarised away. A candidate is QUALIFIED only if EVERY required group
 * qualifies.
 */
public record Adjudication(
        @JsonProperty("schema") String schema,
        @JsonProperty("spec_sha256") String specSha256,
        @JsonProperty("batch_sha256") String batchSha256,
        @JsonProperty("status") Status status,
        @JsonProperty("refusal") String refusal,
        @JsonProperty("family_size") int familySize,
        @JsonProperty("alpha_per_interval") double alphaPerInterval,
        @JsonProperty("baseline") Map<String, Cell> baseline,
        @JsonProperty("candidates") Map<String, CandidateResult> candidates,
        @JsonProperty("illustrative") boolean illustrative,
        @JsonProperty("statement") String statement,
        @JsonProperty("latency") @com.fasterxml.jackson.annotation.JsonInclude(
                com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Map<String, LatencyBound> latency) {

    /** Without a latency gate: the result as it was before the gate existed. */
    public Adjudication(String schema, String specSha256, String batchSha256, Status status, String refusal,
                        int familySize, double alphaPerInterval, Map<String, Cell> baseline,
                        Map<String, CandidateResult> candidates, boolean illustrative, String statement) {
        this(schema, specSha256, batchSha256, status, refusal, familySize, alphaPerInterval, baseline, candidates,
                illustrative, statement, null);
    }

    /** One model's pooled latency quantile interval (milliseconds); a null side is unbounded (too few rows). */
    public record LatencyBound(@JsonProperty("n") long n, @JsonProperty("quantile") double quantile,
                               @JsonProperty("lower_ms") Double lowerMs, @JsonProperty("upper_ms") Double upperMs) {
    }

    public static final String SCHEMA = "pointsman.quality-adjudication/v1";

    /** ADJUDICATED: the batch was valid and every candidate has a verdict. REFUSED / UNSUPPORTED: no verdicts. */
    public enum Status { ADJUDICATED, REFUSED, UNSUPPORTED }

    public enum Verdict { QUALIFIED, REJECTED, INSUFFICIENT, INCOMPLETE }

    public record Cell(@JsonProperty("n") long n, @JsonProperty("successes") long successes,
                       @JsonProperty("severe") long severe, @JsonProperty("missing") long missing,
                       @JsonProperty("success_lower") Double successLower,
                       @JsonProperty("success_upper") Double successUpper,
                       @JsonProperty("severe_lower") Double severeLower,
                       @JsonProperty("severe_upper") Double severeUpper,
                       @JsonProperty("verdict") Verdict verdict,
                       @JsonProperty("reasons") List<String> reasons) {
    }

    public record CandidateResult(@JsonProperty("verdict") Verdict verdict,
                                  @JsonProperty("groups") Map<String, Cell> groups,
                                  @JsonProperty("reasons") List<String> reasons) {
    }

    public static Adjudication refused(Status status, String specSha, String batchSha, String reason) {
        return new Adjudication(SCHEMA, specSha, batchSha, status, reason, 0, 0.0, Map.of(), Map.of(), false,
                "no verdict: " + reason);
    }
}
