package dev.pointsman.gateway.cache;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.json.JsonMapper;
import dev.pointsman.gateway.api.RequestControls;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import java.util.Arrays;

/** Versioned, typed framing. Text intended for embedding is never an exact identity. */
public final class CacheIdentity {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private CacheIdentity() { }

    public static String encode(Object... values) {
        try {
            return JSON.writeValueAsString(values);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Cannot encode cache identity", e);
        }
    }

    public static Object message(ChatMessage m) {
        // contentParts is JsonIgnore on the wire DTO; include it explicitly here.
        return Arrays.asList(m.role(), m.content(), m.contentParts(), m.reasoningContent(),
                m.toolCalls(), m.toolCallId(), m.name());
    }

    public static String semanticHistory(ChatCompletionRequest r) {
        int lastUser = -1;
        for (int i = 0; i < r.messages().size(); i++) {
            if ("user".equals(r.messages().get(i).role())) lastUser = i;
        }
        var history = new java.util.ArrayList<Object>();
        for (int i = 0; i < r.messages().size(); i++) {
            var m = r.messages().get(i);
            // Only the latest question's text is eligible for approximate matching.
            history.add(i == lastUser
                    ? Arrays.asList(m.role(), null, m.contentParts().stream().filter(p -> !p.isText()).toList(),
                        m.reasoningContent(), m.toolCalls(), m.toolCallId(), m.name())
                    : message(m));
        }
        return encode(history);
    }

    public static String request(ChatCompletionRequest r) {
        return encode("request-v2", r.model(), r.temperature(), r.serviceTier(),
                r.messages().stream().map(CacheIdentity::message).toList(),
                r.tools(), r.toolChoice(), r.parallelToolCalls(), RequestControls.cacheKey(r));
    }
}
