package io.illg.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A single message in a conversation turn.
 *
 * <p>Used in both directions:
 * <ul>
 *   <li><strong>Request</strong> — the conversation history the client sends
 *       (roles: {@code system}, {@code user}, {@code assistant})</li>
 *   <li><strong>Response</strong> — the assistant's reply produced by whichever
 *       upstream provider (OpenAI, Anthropic, Ollama) handled the request</li>
 * </ul>
 *
 * <p>The field names follow the OpenAI wire convention so that any
 * OpenAI-compatible client can read both request and response messages without
 * modification, regardless of which provider generated the content.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatMessage(String role, String content) {
}
