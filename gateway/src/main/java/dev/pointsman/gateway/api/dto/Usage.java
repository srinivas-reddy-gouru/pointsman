package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Token usage information included in non-streaming responses.
 *
 * <p>Field names follow the OpenAI wire convention ({@code prompt_tokens},
 * {@code completion_tokens}, {@code total_tokens}) so that any OpenAI-compatible
 * client can read them without modification.
 *
 * <p>Provider availability:
 * <ul>
 *   <li><strong>OpenAI</strong> — always present in sync responses</li>
 *   <li><strong>Anthropic</strong> — always present</li>
 *   <li><strong>Ollama</strong> — may be absent; the response {@code usage} field
 *       will be {@code null} if the model does not report token counts</li>
 * </ul>
 */
public record Usage(
    @JsonProperty("prompt_tokens")     int promptTokens,
    @JsonProperty("completion_tokens") int completionTokens,
    @JsonProperty("total_tokens")      int totalTokens
) {
}
