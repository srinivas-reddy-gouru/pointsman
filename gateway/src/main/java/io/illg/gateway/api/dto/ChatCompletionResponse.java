package io.illg.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * Gateway non-streaming response body for {@code POST /v1/chat/completions}.
 *
 * <p>Follows the OpenAI wire format regardless of which upstream provider
 * (OpenAI, Anthropic, Ollama) handled the request. Clients always receive a
 * consistent shape — provider-specific response fields are mapped and discarded
 * by the provider adapters before this object is constructed.
 *
 * <ul>
 *   <li>{@code object} is always {@code "chat.completion"}</li>
 *   <li>{@code created} is epoch-seconds (UTC)</li>
 *   <li>{@code usage} may be {@code null} for providers that do not return token counts (e.g. Ollama)</li>
 * </ul>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatCompletionResponse(
    String id,
    String object,
    long created,
    String model,
    List<ChatChoice> choices,
    Usage usage
) {
}
