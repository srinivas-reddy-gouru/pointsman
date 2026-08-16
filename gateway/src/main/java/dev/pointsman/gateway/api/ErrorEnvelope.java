package dev.pointsman.gateway.api;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The one builder for OpenAI's four-field error envelope:
 * <pre>
 * {"error": {"message": "...", "type": "...", "param": null, "code": "context_length_exceeded"}}
 * </pre>
 *
 * <p>All four fields are ALWAYS present — {@code param}/{@code code} serialize as JSON {@code null}
 * when inapplicable, matching what OpenAI and LiteLLM emit and what SDK retry/classification layers
 * expect. Built on a null-tolerant map (not {@code Map.of}) precisely so the nulls survive into the
 * JSON. Used by every envelope emitter: the exception handlers, the auth filter, and the in-band SSE
 * error event.
 */
public final class ErrorEnvelope {

    private ErrorEnvelope() { }

    public static Map<String, Object> of(String message, String type, String param, String code) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", message);
        error.put("type", type);
        error.put("param", param);
        error.put("code", code);
        return Map.of("error", error);
    }
}
