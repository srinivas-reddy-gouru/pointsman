package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;

/**
 * GR-2 (Ruling G-A): the optional {@code guardrail_results} body extension — the caller-visible
 * mirror of the per-request guardrail outcome. Present only when
 * {@code pointsman.guardrails.expose-results-in-body=true} (default false: strict OpenAI-shape
 * compatibility), only on non-streamed JSON responses, and only when there is something to say
 * (silence = clean).
 *
 * <p>Content-safety is absolute (Ruling G-B): rule names and counts only — never entity values,
 * matched patterns, or message fragments. A {@code transformed} count of {@code null} means the
 * rule redacted but did not report a count (the pre-counted-factory contract).
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record GuardrailResults(
        List<String> flagged,
        Map<String, Integer> transformed,
        List<Degraded> degraded) {

    /** One rule that could not run this request, and which way it failed (always "open" here —
     *  fail-closed is disclosed by the 503 {@code guardrail_unavailable} envelope, not this field). */
    public record Degraded(String rule, String failed) { }
}
