package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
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
    String serviceTier
) {
    /** Pre-slice-② shape (existing callers/tests): no service tier. */
    public ChatCompletionRequest(String model, List<ChatMessage> messages, Integer maxTokens,
                                 Double temperature, Boolean stream) {
        this(model, messages, maxTokens, temperature, stream, null);
    }

    /** Null-safe convenience accessor so callers don't have to box-check everywhere. */
    public boolean isStreaming() {
        return Boolean.TRUE.equals(stream);
    }

    /** A copy with the model replaced — used after front-door resolution; everything else preserved. */
    public ChatCompletionRequest withModel(String newModel) {
        return new ChatCompletionRequest(newModel, messages, maxTokens, temperature, stream, serviceTier);
    }

    /** A copy with {@code service_tier} replaced (null = stripped) — the REQ-S9-08 gate: the
     *  tier is forwarded only to providers whose model record claims {@code service_tiers}. */
    public ChatCompletionRequest withServiceTier(String tier) {
        return new ChatCompletionRequest(model, messages, maxTokens, temperature, stream, tier);
    }

    /** Step 0 (guardrails v0.2): a copy with the messages replaced, every other component verbatim —
     *  the ONE way a mutator/redactor rebuilds a request. Hand-rebuilding through a positional ctor
     *  is how {@code service_tier} silently dropped on redaction (the category this closes: a new
     *  component is preserved here by construction, not by every mutator remembering it). */
    public ChatCompletionRequest withMessages(List<ChatMessage> newMessages) {
        return new ChatCompletionRequest(model, newMessages, maxTokens, temperature, stream, serviceTier);
    }
}
