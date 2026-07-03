package io.illg.gateway.proxy;

import io.illg.gateway.api.dto.ChatChoice;
import io.illg.gateway.api.dto.ChatChoiceDelta;
import io.illg.gateway.api.dto.ChatChunk;
import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.api.dto.Usage;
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
        List<Message> messages = req.messages().stream()
                .map(OpenAiDtoMapper::toAiMessage)
                .toList();

        OpenAiChatOptions.Builder optBuilder = OpenAiChatOptions.builder()
                .model(req.model());
        if (req.temperature() != null) {
            optBuilder.temperature(req.temperature());
        }
        if (req.maxTokens() != null) {
            optBuilder.maxTokens(req.maxTokens());
        }

        return new Prompt(messages, optBuilder.build());
    }

    static Message toAiMessage(ChatMessage msg) {
        return switch (msg.role()) {
            case "system"    -> new SystemMessage(msg.content());
            case "assistant" -> new AssistantMessage(msg.content());
            default          -> new UserMessage(msg.content());   // "user" or unknown
        };
    }

    static ChatCompletionResponse mapResponse(ChatResponse aiResponse, String model) {
        Generation generation = aiResponse.getResult();

        String content = Optional.ofNullable(generation)
                .map(Generation::getOutput)
                .map(AssistantMessage::getText)
                .orElse("");

        String finishReason = extractFinishReason(generation);

        var choice = new ChatChoice(0, new ChatMessage("assistant", content), finishReason);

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
        Generation result = aiChunk.getResult();

        String content = Optional.ofNullable(result)
                .map(Generation::getOutput)
                .map(AssistantMessage::getText)
                .orElse(null);

        String finishReason = extractFinishReason(result);

        var delta  = new ChatMessage("assistant", content);
        var choice = new ChatChoiceDelta(0, delta, finishReason);

        return new ChatChunk(id, "chat.completion.chunk", created, model, List.of(choice));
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
