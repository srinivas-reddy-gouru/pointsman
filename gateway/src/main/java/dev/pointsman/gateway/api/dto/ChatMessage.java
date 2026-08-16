package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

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
 * <h2>Multimodal content (OpenAI format)</h2>
 * <p>The OpenAI {@code content} field is either a plain string or an <em>array</em> of parts
 * ({@code {"type":"text"}} / {@code {"type":"image_url"}}). Both are accepted at ingestion. Text parts
 * are concatenated into {@link #content()} so every existing text-path consumer (guardrails, cache,
 * provider adapters) keeps working unchanged; image parts are preserved in {@link #contentParts()} so
 * the router can route an image request to a vision-capable model ({@link #hasImage()}).
 *
 * <p>The field names follow the OpenAI wire convention so any OpenAI-compatible client works unmodified.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatMessage(String role, String content, @JsonIgnore List<ContentPart> contentParts,
                          @JsonProperty("reasoning_content") String reasoningContent) {

    public ChatMessage {
        contentParts = contentParts == null ? List.of() : List.copyOf(contentParts);
    }

    /** Backward-compatible text-only message — the form the gateway builds internally. */
    public ChatMessage(String role, String content) {
        this(role, content, List.of(), null);
    }

    /** Pre-reasoning shape — every existing caller; {@code reasoning_content} stays absent. */
    public ChatMessage(String role, String content, List<ContentPart> contentParts) {
        this(role, content, contentParts, null);
    }

    /**
     * Deserializes the OpenAI {@code content} (a string or an array of parts). Text is flattened into
     * {@link #content()}; image parts are kept in {@link #contentParts()} for capability-aware routing.
     */
    @JsonCreator
    static ChatMessage fromJson(@JsonProperty("role") String role,
                                @JsonProperty("content") JsonNode content) {
        if (content == null || content.isNull()) {
            return new ChatMessage(role, null, List.of());
        }
        if (!content.isArray()) {
            return new ChatMessage(role, content.asText(), List.of());
        }
        List<ContentPart> parts = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        for (JsonNode part : content) {
            String type = part.path("type").asText("");
            if ("image_url".equals(type)) {
                parts.add(ContentPart.image(part.path("image_url").path("url").asText(null)));
            } else if (type.isEmpty() || "text".equals(type) || part.has("text")) {
                // Text part or a bare string element — flattened into content() as before.
                String t = part.has("text") ? part.path("text").asText("") : part.asText("");
                parts.add(ContentPart.text(t));
                if (!t.isEmpty()) {
                    if (text.length() > 0) {
                        text.append('\n');
                    }
                    text.append(t);
                }
            } else {
                // Audio/file/unknown: the TYPE must survive to requires(r) extraction
                // (REQ-S3-01) — flattening these to text would route an audio request to a
                // text-only model. Payload proxying for them is v0.2; the type is enough here.
                parts.add(ContentPart.other(type));
            }
        }
        return new ChatMessage(role, text.toString(), parts);
    }

    /** Whether any content part is an image — the signal the constraint filter uses to require vision. */
    @JsonIgnore
    public boolean hasImage() {
        return contentParts.stream().anyMatch(ContentPart::isImage);
    }
}
