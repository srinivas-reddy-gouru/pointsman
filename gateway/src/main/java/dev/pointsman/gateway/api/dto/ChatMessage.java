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
 *       (roles: {@code system}, {@code developer} - instructions, the same class as system -
 *       {@code user}, {@code assistant}, {@code tool}; an unknown role is refused at the door
 *       with a 400 naming it, never demoted to user - September 2026 review, G07)</li>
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
 * <h2>Why every wire field must appear in {@link #fromJson}</h2>
 * <p>This record deserializes through an explicit {@link JsonCreator} in properties mode, and for a
 * record that creator is the WHOLE read path: there are no setters and no fields to inject, so a
 * property absent from its parameter list is silently discarded on read. Adding a component with a
 * {@code @JsonProperty} therefore does NOT make it readable — it makes it writable only. The
 * round-trip pins in {@code ToolWireShapeTest} exist because that asymmetry is invisible in review.
 *
 * <p><strong>This is the only DTO in the package carrying the hazard, and only because it is the
 * only one with a hand-written creator.</strong> {@code ChatChoice}, {@code ChatChoiceDelta},
 * {@code ChatChunk}, {@code ChatCompletionRequest}, {@code ChatCompletionResponse},
 * {@code ContentPart}, {@code FeedbackRequest}, {@code GuardrailResults}, {@code ModelInfo},
 * {@code ModelListResponse} and {@code Usage} declare no {@code @JsonCreator}, so Jackson uses the
 * canonical constructor and every component is readable BY CONSTRUCTION - a new component there
 * cannot be write-only. The rule, stated so it outlives this file: <em>adding an explicit creator
 * to a record inherits this obligation, and every wire field must then appear in its parameter
 * list.</em> If a second DTO ever grows one, this paragraph is what it needs to have read.
 *
 * <p>The field names follow the OpenAI wire convention so any OpenAI-compatible client works unmodified.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ChatMessage(String role, String content, @JsonIgnore List<ContentPart> contentParts,
                          @JsonProperty("reasoning_content") String reasoningContent,
                          @JsonProperty("tool_calls") List<ToolCall> toolCalls,
                          @JsonProperty("tool_call_id") String toolCallId,
                          String name) {

    public ChatMessage {
        // contentParts normalises to empty because it is @JsonIgnore — it never reaches the wire,
        // so collapsing absent into empty costs no fidelity and spares every consumer a null check.
        // toolCalls deliberately does NOT normalise: it IS serialized, and an empty list would put
        // "tool_calls": [] on a plain user message, which is a different request than one without.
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

    /** Pre-tools shape — every existing caller, including the provider adapters that attach
     *  reasoning. A message the gateway constructs itself carries no tool call. */
    public ChatMessage(String role, String content, List<ContentPart> contentParts,
                       String reasoningContent) {
        this(role, content, contentParts, reasoningContent, null, null, null);
    }

    /**
     * Deserializes the OpenAI {@code content} (a string or an array of parts). Text is flattened into
     * {@link #content()}; image parts are kept in {@link #contentParts()} for capability-aware routing.
     *
     * <p>Every other wire field is threaded through explicitly. {@code tool_calls} and
     * {@code tool_call_id} must survive the read because the SECOND turn of a tool conversation
     * arrives carrying an assistant message the gateway itself emitted on the first — drop them and
     * the model is handed a tool result it has no record of requesting.
     */
    @JsonCreator
    static ChatMessage fromJson(@JsonProperty("role") String role,
                                @JsonProperty("content") JsonNode content,
                                @JsonProperty("reasoning_content") String reasoningContent,
                                @JsonProperty("tool_calls") List<ToolCall> toolCalls,
                                @JsonProperty("tool_call_id") String toolCallId,
                                @JsonProperty("name") String name) {
        if (content == null || content.isNull()) {
            // An assistant message that ONLY calls tools has null content — the normal shape, not
            // an error, and the reason this branch must carry the tool fields rather than bail.
            return new ChatMessage(role, null, List.of(), reasoningContent, toolCalls, toolCallId, name);
        }
        if (!content.isArray()) {
            return new ChatMessage(role, content.asText(), List.of(), reasoningContent,
                    toolCalls, toolCallId, name);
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
        return new ChatMessage(role, text.toString(), parts, reasoningContent,
                toolCalls, toolCallId, name);
    }

    /**
     * This message with its TEXT changed and every other component kept: role, the non-text
     * content parts (an image stays an image), {@code reasoning_content}, {@code tool_calls},
     * {@code tool_call_id} and {@code name}. The message-level twin of the request's
     * {@code withMessages} and the response's {@code withChoices}: six guardrail sites used to
     * rebuild a changed message with the two-argument constructor, which zeroes the other five
     * components, so input PII redaction dropped a request's images, output redaction dropped
     * valid tool calls while leaving {@code finish_reason} at {@code tool_calls}, and a redacted
     * tool result lost the call id that made it valid upstream (September 2026 review, G08).
     *
     * <p>The text parts are REPLACED by one part carrying the new text (the flattened
     * {@code content} is a join of them, so they cannot be mapped back one to one); an original
     * unredacted text part is never kept beside a redacted string. Non-text parts keep their
     * order, and a message that had no text part gains none.
     */
    public ChatMessage withContent(String newContent) {
        List<ContentPart> parts = new ArrayList<>(contentParts.size());
        boolean textPlaced = false;
        for (ContentPart p : contentParts) {
            if (p.isText()) {
                if (!textPlaced) {
                    parts.add(ContentPart.text(newContent == null ? "" : newContent));
                    textPlaced = true;
                }
            } else {
                parts.add(p);
            }
        }
        return new ChatMessage(role, newContent, parts, reasoningContent, toolCalls, toolCallId, name);
    }

    /** Whether any content part is an image — the signal the constraint filter uses to require vision. */
    @JsonIgnore
    public boolean hasImage() {
        return contentParts.stream().anyMatch(ContentPart::isImage);
    }
}
