package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;

import java.util.List;

/**
 * Gateway request body for {@code POST /v1/chat/completions}.
 *
 * <p>Follows the OpenAI wire format so that any OpenAI-compatible client (Python
 * {@code openai} SDK, LangChain, LlamaIndex, etc.) works without modification.
 * Internally the gateway routes to OpenAI, Anthropic, or Ollama based on the
 * {@code model} field — the client never needs to know which provider handled it.
 *
 * <p>Unknown JSON fields in the request body are silently ignored by Jackson,
 * ensuring forward-compatibility with newer OpenAI client versions.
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
    Boolean parallelToolCalls
) {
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

    /** A copy with the model replaced — used after front-door resolution; everything else preserved. */
    public ChatCompletionRequest withModel(String newModel) {
        return new ChatCompletionRequest(newModel, messages, maxTokens, temperature, stream,
                serviceTier, tools, toolChoice, parallelToolCalls);
    }

    /** A copy with {@code service_tier} replaced (null = stripped) — the REQ-S9-08 gate: the
     *  tier is forwarded only to providers whose model record claims {@code service_tiers}. */
    public ChatCompletionRequest withServiceTier(String tier) {
        return new ChatCompletionRequest(model, messages, maxTokens, temperature, stream,
                tier, tools, toolChoice, parallelToolCalls);
    }

    /** Step 0 (guardrails v0.2): a copy with the messages replaced, every other component verbatim —
     *  the ONE way a mutator/redactor rebuilds a request. Hand-rebuilding through a positional ctor
     *  is how {@code service_tier} silently dropped on redaction (the category this closes: a new
     *  component is preserved here by construction, not by every mutator remembering it). */
    public ChatCompletionRequest withMessages(List<ChatMessage> newMessages) {
        return new ChatCompletionRequest(model, newMessages, maxTokens, temperature, stream,
                serviceTier, tools, toolChoice, parallelToolCalls);
    }
}
