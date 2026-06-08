package io.illg.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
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
    @NotBlank(message = "model must not be blank")
    String model,

    @NotEmpty(message = "messages must not be empty")
    @Valid
    List<ChatMessage> messages,

    @JsonProperty("max_tokens")
    Integer maxTokens,

    Double temperature,

    /** When true the response is an SSE stream; when false (default) it is a JSON object. */
    Boolean stream
) {
    /** Null-safe convenience accessor so callers don't have to box-check everywhere. */
    public boolean isStreaming() {
        return Boolean.TRUE.equals(stream);
    }
}
