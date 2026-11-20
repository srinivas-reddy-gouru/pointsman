package dev.pointsman.gateway.api;

import com.fasterxml.jackson.databind.JsonNode;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ToolDefinition;
import dev.pointsman.gateway.exception.UnsupportedRequestControlException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The request-control vocabulary, decided at the door (September 2026 review, G06, ruling R5).
 * Three classes, and the point of this class is that they are told apart here rather than by
 * what Jackson happened to drop:
 * <ul>
 *   <li>{@link #IMPLEMENTED}: parsed, validated, in the cache key where they change the answer,
 *       forwarded by the adapters that can (each adapter refuses what it cannot, see
 *       {@link #refuseUnsupported});</li>
 *   <li>{@link #REFUSED}: recognised, answer-affecting, not implemented in this release, so a
 *       400 naming the field - never a 200 with the field discarded;</li>
 *   <li>{@link #TOLERATED}: metadata that does not change the answer, dropped on purpose and
 *       NOT declared on the DTO (a test pins that).</li>
 * </ul>
 */
public final class RequestControls {

    public static final Set<String> IMPLEMENTED = Set.of("max_completion_tokens", "stop", "top_p", "seed",
            "presence_penalty", "frequency_penalty", "logit_bias", "logprobs", "top_logprobs", "tools[].function.strict");

    public static final Set<String> REFUSED = Set.of("response_format", "n", "audio", "modalities",
            "prediction", "web_search_options");

    public static final Set<String> TOLERATED = Set.of("user", "metadata", "store", "prompt_cache_key",
            "safety_identifier", "stream_options");

    /** Content-part types the gateway does not proxy (R5: file content and audio are refused clearly). */
    public static final Set<String> REFUSED_PART_TYPES = Set.of("file", "input_audio");

    /** OpenAI's ceiling on stop sequences. */
    static final int MAX_STOP_SEQUENCES = 4;

    private RequestControls() { }

    public static void validate(ChatCompletionRequest request) {
        if (request == null) {
            return;
        }
        if (request.responseFormat() != null && !request.responseFormat().isNull()) {
            throw new UnsupportedRequestControlException("response_format",
                    "structured output is not implemented in this release; the request would have been "
                            + "answered in prose and the field discarded");
        }
        if (request.n() != null && request.n() != 1) {
            throw new UnsupportedRequestControlException("n", "only n=1 is supported; " + request.n()
                    + " choices were requested and one would have been returned");
        }
        refuseIfPresent("audio", request.audio());
        refuseIfPresent("modalities", request.modalities());
        refuseIfPresent("prediction", request.prediction());
        refuseIfPresent("web_search_options", request.webSearchOptions());
        if (request.maxCompletionTokens() != null && request.maxTokens() != null
                && !request.maxCompletionTokens().equals(request.maxTokens())) {
            throw new UnsupportedRequestControlException("max_completion_tokens",
                    "max_tokens and max_completion_tokens are one cap under two names and were sent with "
                            + "different values (" + request.maxTokens() + " and " + request.maxCompletionTokens() + ")");
        }
        // An explicit cap is treated as a contract the gateway will not shrink, so a cap of zero
        // or less is a request for no answer at all. It reached the provider before because
        // nothing range-checked it and the context arithmetic reads an explicit cap as given.
        Integer cap = request.maxCompletionTokens() != null ? request.maxCompletionTokens() : request.maxTokens();
        if (cap != null && cap < 1) {
            throw new UnsupportedRequestControlException(
                    request.maxCompletionTokens() != null ? "max_completion_tokens" : "max_tokens",
                    "must be at least 1; " + cap + " asks the model to produce nothing");
        }
        validateStop(request.stop());
        if (request.messages() != null) {
            for (int i = 0; i < request.messages().size(); i++) {
                var parts = request.messages().get(i).contentParts();
                if (parts == null) {
                    continue;
                }
                for (int j = 0; j < parts.size(); j++) {
                    String type = parts.get(j).type();
                    if (REFUSED_PART_TYPES.contains(type)) {
                        throw new UnsupportedRequestControlException("messages[" + i + "].content[" + j + "].type",
                                "'" + type + "' content is not proxied in this release (text and image_url are)");
                    }
                }
            }
        }
        if (request.topLogprobs() != null && !Boolean.TRUE.equals(request.logprobs())) {
            throw new UnsupportedRequestControlException("top_logprobs", "requires logprobs: true");
        }
    }

    private static void refuseIfPresent(String field, JsonNode value) {
        if (value != null && !value.isNull()) {
            throw new UnsupportedRequestControlException(field, "not supported in this release");
        }
    }

    private static void validateStop(JsonNode stop) {
        if (stop == null || stop.isNull() || stop.isTextual()) {
            return;
        }
        if (!stop.isArray()) {
            throw new UnsupportedRequestControlException("stop", "must be a string or an array of strings");
        }
        if (stop.size() > MAX_STOP_SEQUENCES) {
            throw new UnsupportedRequestControlException("stop", "at most " + MAX_STOP_SEQUENCES + " sequences");
        }
        for (JsonNode node : stop) {
            if (!node.isTextual()) {
                throw new UnsupportedRequestControlException("stop", "must be a string or an array of strings");
            }
        }
    }

    /**
     * The controls this request carries, by wire name, for an adapter's refusal and for the
     * cache key. Only the implemented controls appear (the refused ones never pass the door).
     */
    public static Map<String, Object> present(ChatCompletionRequest request) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> stop = request.stopSequences();
        if (stop != null && !stop.isEmpty()) {
            out.put("stop", stop);
        }
        if (request.topP() != null) {
            out.put("top_p", request.topP());
        }
        if (request.seed() != null) {
            out.put("seed", request.seed());
        }
        if (request.presencePenalty() != null) {
            out.put("presence_penalty", request.presencePenalty());
        }
        if (request.frequencyPenalty() != null) {
            out.put("frequency_penalty", request.frequencyPenalty());
        }
        if (request.logitBias() != null && !request.logitBias().isEmpty()) {
            out.put("logit_bias", new java.util.TreeMap<>(request.logitBias()));
        }
        if (request.logprobs() != null) {
            out.put("logprobs", request.logprobs());
        }
        if (request.topLogprobs() != null) {
            out.put("top_logprobs", request.topLogprobs());
        }
        if (request.tools() != null) {
            // the VALUE, not the presence: strict:true and strict:false are different answers
            // (schema adherence), and only true asks an adapter for something
            List<Boolean> strict = new java.util.ArrayList<>();
            for (ToolDefinition tool : request.tools()) {
                strict.add(tool.function() == null ? null : tool.function().strict());
            }
            if (strict.stream().anyMatch(java.util.Objects::nonNull)) {
                out.put("tools[].function.strict", strict);
            }
        }
        return out;
    }

    /**
     * An adapter's honest refusal: for each control this request carries that the adapter
     * cannot forward, a 400 naming it. Called from the adapter's prompt build, so a request that
     * reaches a provider carries only what that provider will actually see.
     */
    public static void refuseUnsupported(ChatCompletionRequest request, String adapter, Set<String> unsupported) {
        for (String field : burdens(request)) {
            if (unsupported.contains(field)) {
                throw UnsupportedRequestControlException.forAdapter(field, adapter);
            }
        }
    }

    /** The controls an adapter must be able to forward: everything present, except that a
     *  {@code strict} that is nowhere true asks for nothing. */
    public static Set<String> burdens(ChatCompletionRequest request) {
        Map<String, Object> present = present(request);
        Object strict = present.get("tools[].function.strict");
        if (strict instanceof List<?> flags && flags.stream().noneMatch(Boolean.TRUE::equals)) {
            present.remove("tools[].function.strict");
        }
        return present.keySet();
    }

    /** The controls as key text for the cache: what changes the answer must change the key. */
    public static String cacheKey(ChatCompletionRequest request) {
        Map<String, Object> present = present(request);
        return present.isEmpty() ? "" : dev.pointsman.gateway.cache.CacheIdentity.encode(present);
    }
}
