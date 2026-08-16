package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatChoiceDelta;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.registry.QuirkSet;
import dev.pointsman.gateway.api.dto.Usage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The OpenAI-shaped DTO ⇄ Spring AI translation, extracted from {@link OpenAiProvider} verbatim so
 * the dynamic row-parameterized adapter ({@link OpenAiCompatibleProvider}) shares one mapping with
 * the code-backed bean — identical wire behavior, one place to fix it.
 */
final class OpenAiDtoMapper {

    private OpenAiDtoMapper() { }

    static Prompt buildPrompt(ChatCompletionRequest req) {
        return buildPrompt(req, QuirkSet.DEFAULTS, false);
    }

    /**
     * Quirk-aware prompt construction. With {@link QuirkSet#DEFAULTS} this is byte-identical to the
     * code-backed OpenAI adapter's behavior; each quirk changes exactly one thing:
     * {@code temperatureClamp} clamps, {@code systemRole:prepend_user} folds system messages into
     * the first user turn, {@code maxTokensField} picks which wire field carries the limit, and
     * {@code streamUsage:stream_options} requests usage on streams. ({@code systemRole:developer}
     * is wire-level — applied by the cache-owned HTTP client, not here.)
     */
    static Prompt buildPrompt(ChatCompletionRequest req, QuirkSet quirks, boolean streaming) {
        List<ChatMessage> source = quirks.systemRole() == QuirkSet.SystemRole.PREPEND_USER
                ? QuirkTransforms.foldSystemIntoFirstUser(req.messages())
                : req.messages();
        List<Message> messages = source.stream()
                .map(OpenAiDtoMapper::toAiMessage)
                .toList();

        OpenAiChatOptions.Builder optBuilder = OpenAiChatOptions.builder()
                .model(req.model());
        Double temperature = QuirkTransforms.clampTemperature(req.temperature(), quirks.temperatureClamp());
        if (temperature != null) {
            optBuilder.temperature(temperature);
        }
        if (req.maxTokens() != null) {
            if (quirks.maxTokensField() == QuirkSet.MaxTokensField.MAX_COMPLETION_TOKENS) {
                optBuilder.maxCompletionTokens(req.maxTokens());
            } else {
                optBuilder.maxTokens(req.maxTokens());
            }
        }

        OpenAiChatOptions options = optBuilder.build();
        if (streaming && quirks.streamUsage() == QuirkSet.StreamUsage.STREAM_OPTIONS) {
            // The Builder has no streamOptions method in 1.1.0 — only the setter on the built object.
            options.setStreamOptions(
                    org.springframework.ai.openai.api.OpenAiApi.ChatCompletionRequest.StreamOptions.INCLUDE_USAGE);
        }
        if (req.serviceTier() != null) {
            // REQ-S9-08 passthrough: the router's gate already stripped it for models whose
            // record lacks the service_tiers feature — if it survives to here, forward it.
            options.setServiceTier(req.serviceTier());
        }
        return new Prompt(messages, options);
    }

    static Message toAiMessage(ChatMessage msg) {
        return switch (msg.role()) {
            case "system"    -> new SystemMessage(msg.content());
            case "assistant" -> new AssistantMessage(msg.content());
            default          -> new UserMessage(msg.content());   // "user" or unknown
        };
    }

    static ChatCompletionResponse mapResponse(ChatResponse aiResponse, String model) {
        return mapResponse(aiResponse, model, null);
    }

    /**
     * {@code reasoning} is the already-resolved pass-through value (the adapter combines the
     * reasoningField quirk, the client's opt-in, and the wire capture) — null means DROP, the
     * strict-compliance default.
     */
    static ChatCompletionResponse mapResponse(ChatResponse aiResponse, String model, String reasoning) {
        Generation generation = aiResponse.getResult();

        String content = Optional.ofNullable(generation)
                .map(Generation::getOutput)
                .map(AssistantMessage::getText)
                .orElse("");

        String finishReason = extractFinishReason(generation);

        var choice = new ChatChoice(0,
                new ChatMessage("assistant", content, List.of(), reasoning), finishReason);

        Usage usage = null;
        if (aiResponse.getMetadata() != null && aiResponse.getMetadata().getUsage() != null) {
            var u = aiResponse.getMetadata().getUsage();
            int prompt     = u.getPromptTokens()     != null ? u.getPromptTokens()     : 0;
            int completion = u.getCompletionTokens() != null ? u.getCompletionTokens() : 0;
            usage = new Usage(prompt, completion, prompt + completion);
        }

        return new ChatCompletionResponse(
                generateId(), "chat.completion", Instant.now().getEpochSecond(),
                model, List.of(choice), usage);
    }

    static ChatChunk mapChunk(ChatResponse aiChunk, String model, String id, long created) {
        return mapChunk(aiChunk, model, id, created, false);
    }

    /** Streaming twin of the reasoning policy — R1-style reasoning DELTAS attach only on opt-in. */
    static ChatChunk mapChunk(ChatResponse aiChunk, String model, String id, long created,
                              boolean includeReasoning) {
        Generation result = aiChunk.getResult();

        String content = Optional.ofNullable(result)
                .map(Generation::getOutput)
                .map(AssistantMessage::getText)
                .orElse(null);

        String finishReason = extractFinishReason(result);
        String reasoning = includeReasoning ? QuirkTransforms.reasoningOf(result) : null;

        var delta  = new ChatMessage("assistant", content, List.of(), reasoning);
        var choice = new ChatChoiceDelta(0, delta, finishReason);

        // Providers that report stream usage do it on ONE (final) chunk; attach it there so the
        // accumulator can ledger real tokens for streamed responses. A zero-total usage object
        // (Spring AI's empty default on ordinary deltas) stays off the wire.
        Usage usage = null;
        if (aiChunk.getMetadata() != null && aiChunk.getMetadata().getUsage() != null
                && aiChunk.getMetadata().getUsage().getTotalTokens() != null
                && aiChunk.getMetadata().getUsage().getTotalTokens() > 0) {
            var u = aiChunk.getMetadata().getUsage();
            usage = new Usage(
                    u.getPromptTokens() != null ? u.getPromptTokens() : 0,
                    u.getCompletionTokens() != null ? u.getCompletionTokens() : 0,
                    u.getTotalTokens().intValue());
        }
        return new ChatChunk(id, "chat.completion.chunk", created, model, List.of(choice), usage);
    }

    static String extractFinishReason(Generation generation) {
        return Optional.ofNullable(generation)
                .map(Generation::getMetadata)
                .map(ChatGenerationMetadata::getFinishReason)
                .map(String::toLowerCase)
                .filter(s -> !s.isBlank())
                .orElse(null);
    }

    static String generateId() {
        return "chatcmpl-" + UUID.randomUUID().toString().replace("-", "");
    }
}
