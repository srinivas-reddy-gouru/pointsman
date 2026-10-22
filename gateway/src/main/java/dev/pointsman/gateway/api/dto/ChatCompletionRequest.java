package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;

import java.util.List;
import java.util.Map;

/**
 * Gateway request body for {@code POST /v1/chat/completions}.
 *
 * <p>Follows the OpenAI wire format so that any OpenAI-compatible client (Python
 * {@code openai} SDK, LangChain, LlamaIndex, etc.) works without modification.
 * Internally the gateway routes to OpenAI, Anthropic, or Ollama based on the
 * {@code model} field — the client never needs to know which provider handled it.
 *
 * <p><b>Which fields exist here, and why (September 2026 review, G06, ruling R5).</b> Spring
 * Boot's Jackson tolerance ({@code FAIL_ON_UNKNOWN_PROPERTIES=false}) drops any field this record
 * does not declare, so "not declared" used to mean "accepted with a 200 and never sent upstream":
 * a caller's {@code max_completion_tokens}, {@code response_format} and {@code stop} all vanished
 * in silence. Two cases are now told apart IN THE CODE rather than implied:
 * <ul>
 *   <li><b>Implemented</b> controls are declared and threaded end to end (parsing, the door,
 *       the token estimate, the cache key, each adapter): {@code max_completion_tokens} (an
 *       alias of {@code max_tokens}, folded in the compact constructor so every reader sees one
 *       cap), {@code stop}, {@code top_p}, {@code seed}, {@code presence_penalty},
 *       {@code frequency_penalty}, {@code logit_bias}, {@code logprobs}, {@code top_logprobs},
 *       and a tool definition's {@code strict}. An adapter that cannot honour one refuses it
 *       with a 400 naming it ({@link dev.pointsman.gateway.api.RequestControls}).</li>
 *   <li><b>Recognised but unsupported</b> controls are declared ONLY so the door can refuse
 *       them by name with a 400: {@code response_format}, {@code n} other than 1, {@code audio},
 *       {@code modalities}, {@code prediction}, {@code web_search_options}. Nothing reads them
 *       past the door.</li>
 *   <li><b>Tolerated metadata</b> stays undeclared and is dropped, deliberately, because it
 *       does not change the answer: {@code user}, {@code metadata}, {@code store},
 *       {@code prompt_cache_key}, {@code safety_identifier}; and {@code stream_options}, which
 *       the gateway owns (it sets {@code include_usage} itself). The list is
 *       {@link dev.pointsman.gateway.api.RequestControls#TOLERATED}, pinned by a test that they
 *       are not declared here.</li>
 * </ul>
 * Any other unknown field is still dropped: forward compatibility with newer clients, now with
 * the answer-affecting fields taken out of that bucket.
 */
public record ChatCompletionRequest(
    // Optional at the DTO level so a missing model reaches the resolver: it routes to the configured
    // default-tier when set, otherwise the controller returns an OpenAI-compatible 400 (model required).
    String model,

    @NotEmpty(message = "messages must not be empty")
    @Valid
    List<ChatMessage> messages,

    @JsonProperty("max_tokens")
    Integer maxTokens,

    Double temperature,

    /** When true the response is an SSE stream; when false (default) it is a JSON object. */
    Boolean stream,

    /**
     * OpenAI {@code service_tier} — a PROCESSING tier passthrough (REQ-S9-08): forwarded only
     * to providers whose model record claims the {@code service_tiers} feature; NEVER a routing
     * input. V-14 discipline: BOTH copy sites ({@link #withModel} here and the router's static
     * twin) must carry it, or it silently drops on fallback hops.
     */
    @JsonProperty("service_tier")
    String serviceTier,

    /**
     * OpenAI {@code tools} — the capabilities the client offers the model. Carried on the wire
     * only; nothing downstream reads this yet (the mapper lands in a later commit, and
     * {@code RequirementsExtractor} still hardcodes {@code false} for tools until the last one).
     *
     * <p>Null means ABSENT, and is deliberately not normalised to an empty list: {@code tools: []}
     * and no {@code tools} key are different requests to send upstream, and a record that
     * flattened them would make the difference unrecoverable at the mapper.
     */
    List<ToolDefinition> tools,

    /**
     * OpenAI {@code tool_choice} — held as a raw {@link JsonNode} on purpose. The field is either
     * a string ({@code "auto"}, {@code "none"}, {@code "required"}) or an object naming a
     * function, and the gateway makes no decision from it: it neither routes on it nor branches
     * on it. A sealed type modelling that union would be machinery in service of a value this
     * layer only carries, and it would additionally reject any future variant OpenAI adds.
     */
    @JsonProperty("tool_choice")
    JsonNode toolChoice,

    /** OpenAI {@code parallel_tool_calls}. Boxed so ABSENT stays distinguishable from {@code false} —
     *  the provider's own default differs from an explicit false, and the gateway must not choose. */
    @JsonProperty("parallel_tool_calls")
    Boolean parallelToolCalls,

    // ── R5, implemented controls ────────────────────────────────────────────────────────

    /** The current OpenAI name for the output cap. Folded into {@link #maxTokens} by the compact
     *  constructor when that is absent, so the estimator, the cache, and every adapter read one
     *  cap; kept here verbatim so the door can refuse a request that sends both with different
     *  values. The adapter's quirk decides which NAME goes upstream. */
    @JsonProperty("max_completion_tokens")
    Integer maxCompletionTokens,

    /** A string or an array of up to four strings (OpenAI's shape); held raw and normalised by
     *  {@link #stopSequences()} after the door has checked the shape. */
    JsonNode stop,

    @JsonProperty("top_p")
    Double topP,

    Integer seed,

    @JsonProperty("presence_penalty")
    Double presencePenalty,

    @JsonProperty("frequency_penalty")
    Double frequencyPenalty,

    @JsonProperty("logit_bias")
    Map<String, Integer> logitBias,

    Boolean logprobs,

    @JsonProperty("top_logprobs")
    Integer topLogprobs,

    // ── R5, recognised and refused at the door (declared so they CAN be refused by name) ──

    @JsonProperty("response_format")
    JsonNode responseFormat,

    /** Only 1 is supported; anything else is a 400. */
    Integer n,

    JsonNode audio,

    JsonNode modalities,

    JsonNode prediction,

    @JsonProperty("web_search_options")
    JsonNode webSearchOptions
) {
    /** {@code max_completion_tokens} is {@code max_tokens} under its current name: one cap. */
    public ChatCompletionRequest {
        if (maxTokens == null && maxCompletionTokens != null) {
            maxTokens = maxCompletionTokens;
        }
        // an explicit JSON null is the same as absent for the raw-node controls, so a
        // serialise-then-parse round trip (and a client sending "stop": null) reads as absent
        stop = nullNodeToNull(stop);
        responseFormat = nullNodeToNull(responseFormat);
        audio = nullNodeToNull(audio);
        modalities = nullNodeToNull(modalities);
        prediction = nullNodeToNull(prediction);
        webSearchOptions = nullNodeToNull(webSearchOptions);
    }

    /** Recognise newer answer controls even while this adapter contract cannot honour them. */
    @com.fasterxml.jackson.annotation.JsonAnySetter
    public void unknownControl(String field, JsonNode value) {
        if (("reasoning_effort".equals(field) || "thinking".equals(field))
                && value != null && !value.isNull()) {
            throw new IllegalArgumentException("Unsupported request control: " + field);
        }
    }

    private static JsonNode nullNodeToNull(JsonNode node) {
        return node == null || node.isNull() ? null : node;
    }

    /** Pre-R5 shape: the nine fields every existing caller and test builds with. */
    public ChatCompletionRequest(String model, List<ChatMessage> messages, Integer maxTokens,
                                 Double temperature, Boolean stream, String serviceTier,
                                 List<ToolDefinition> tools, JsonNode toolChoice, Boolean parallelToolCalls) {
        this(model, messages, maxTokens, temperature, stream, serviceTier, tools, toolChoice, parallelToolCalls,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    /**
     * The stop sequences as a list, or null when absent. The door has already refused any
     * other shape; this tolerates one defensively (a lone string, an array of strings).
     */
    public List<String> stopSequences() {
        if (stop == null || stop.isNull()) {
            return null;
        }
        if (stop.isTextual()) {
            return List.of(stop.asText());
        }
        if (stop.isArray()) {
            List<String> out = new java.util.ArrayList<>();
            stop.forEach(node -> out.add(node.asText()));
            return List.copyOf(out);
        }
        return null;
    }
    /** Pre-slice-② shape (existing callers/tests): no service tier. */
    public ChatCompletionRequest(String model, List<ChatMessage> messages, Integer maxTokens,
                                 Double temperature, Boolean stream) {
        this(model, messages, maxTokens, temperature, stream, null);
    }

    /** Pre-tools shape — every existing caller and test. Absent tools is the honest default:
     *  a request the gateway constructs itself (probe, fallback rebuild) offers no tools. */
    public ChatCompletionRequest(String model, List<ChatMessage> messages, Integer maxTokens,
                                 Double temperature, Boolean stream, String serviceTier) {
        this(model, messages, maxTokens, temperature, stream, serviceTier, null, null, null);
    }

    /** Null-safe convenience accessor so callers don't have to box-check everywhere. */
    public boolean isStreaming() {
        return Boolean.TRUE.equals(stream);
    }

    /** Install an outbound default only when neither caller cap alias was supplied. */
    public ChatCompletionRequest applyDefaultOutputCap(int cap) {
        if (maxTokens != null) return this;
        if (cap <= 0) throw new IllegalArgumentException("output cap must be positive");
        return new ChatCompletionRequest(model, messages, cap, temperature, stream,
                serviceTier, tools, toolChoice, parallelToolCalls, null, stop, topP, seed,
                presencePenalty, frequencyPenalty, logitBias, logprobs, topLogprobs,
                responseFormat, n, audio, modalities, prediction, webSearchOptions);
    }

    public ChatCompletionRequest withModel(String newModel) {
        return new ChatCompletionRequest(newModel, messages, maxTokens, temperature, stream,
                serviceTier, tools, toolChoice, parallelToolCalls, maxCompletionTokens, stop, topP, seed,
                presencePenalty, frequencyPenalty, logitBias, logprobs, topLogprobs,
                responseFormat, n, audio, modalities, prediction, webSearchOptions);
    }

    /** A copy with {@code max_tokens} replaced: the effective outbound cap an auxiliary attempt's bound is computed
     *  from (AuxBounds sets {@code max_completion_tokens} separately, through its own copy method). */
    public ChatCompletionRequest withMaxTokens(Integer cap) {
        return new ChatCompletionRequest(model, messages, cap, temperature, stream,
                serviceTier, tools, toolChoice, parallelToolCalls, maxCompletionTokens, stop, topP,
                seed, presencePenalty, frequencyPenalty, logitBias, logprobs, topLogprobs,
                responseFormat, n, audio, modalities, prediction, webSearchOptions);
    }

    /** A copy with {@code max_completion_tokens} replaced. */
    public ChatCompletionRequest withMaxCompletionTokens(Integer cap) {
        return new ChatCompletionRequest(model, messages, maxTokens, temperature, stream,
                serviceTier, tools, toolChoice, parallelToolCalls, cap, stop, topP,
                seed, presencePenalty, frequencyPenalty, logitBias, logprobs, topLogprobs,
                responseFormat, n, audio, modalities, prediction, webSearchOptions);
    }

    /** A copy with {@code service_tier} replaced (null = stripped) — the REQ-S9-08 gate: the
     *  tier is forwarded only to providers whose model record claims {@code service_tiers}. */
    public ChatCompletionRequest withServiceTier(String tier) {
        return new ChatCompletionRequest(model, messages, maxTokens, temperature, stream,
                tier, tools, toolChoice, parallelToolCalls, maxCompletionTokens, stop, topP, seed,
                presencePenalty, frequencyPenalty, logitBias, logprobs, topLogprobs,
                responseFormat, n, audio, modalities, prediction, webSearchOptions);
    }

    /** Step 0 (guardrails v0.2): a copy with the messages replaced, every other component verbatim —
     *  the ONE way a mutator/redactor rebuilds a request. Hand-rebuilding through a positional ctor
     *  is how {@code service_tier} silently dropped on redaction (the category this closes: a new
     *  component is preserved here by construction, not by every mutator remembering it). */
    public ChatCompletionRequest withMessages(List<ChatMessage> newMessages) {
        return new ChatCompletionRequest(model, newMessages, maxTokens, temperature, stream,
                serviceTier, tools, toolChoice, parallelToolCalls, maxCompletionTokens, stop, topP, seed,
                presencePenalty, frequencyPenalty, logitBias, logprobs, topLogprobs,
                responseFormat, n, audio, modalities, prediction, webSearchOptions);
    }
}
