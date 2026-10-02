package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One quality assessment, as submitted to {@code POST /v1/quality/assessments}.
 *
 * <p>There is deliberately no weight, count, alpha, beta or score field: ONE assessment is ONE observation of ONE
 * served decision. Any unknown field - including those - is collected and refused by the handler, so a blended
 * posterior or a weighted rating cannot be imported as several labels (acceptance AQ14). Spring's mapper ignores
 * unknown fields by default, which is why this class collects them instead of relying on the default.
 */
public final class QualityAssessmentRequest {

    @JsonProperty("receipt") public String receipt;
    @JsonProperty("rubric_id") public String rubricId;
    @JsonProperty("rubric_version") public String rubricVersion;
    @JsonProperty("outcome") public String outcome;
    @JsonProperty("severe") public Boolean severe;
    @JsonProperty("source") public String source;
    @JsonProperty("external_id") public String externalId;
    @JsonProperty("revision") public Long revision;
    @JsonProperty("lane") public String lane;
    @JsonProperty("inclusion_probability") public Double inclusionProbability;
    @JsonProperty("evidence_ref") public String evidenceRef;
    @JsonProperty("observed_at") public String observedAt;

    private final Map<String, Object> unknown = new LinkedHashMap<>();

    @JsonAnySetter
    public void unknownField(String name, Object value) {
        if (unknown.size() < 16) {
            unknown.put(name, value);
        }
    }

    public Map<String, Object> unknownFields() {
        return unknown;
    }
}
