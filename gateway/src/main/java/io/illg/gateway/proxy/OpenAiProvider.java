package io.illg.gateway.proxy;

import io.illg.gateway.api.dto.ChatChunk;
import io.illg.gateway.api.dto.ChatChoice;
import io.illg.gateway.api.dto.ChatChoiceDelta;
import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.api.dto.Usage;
import io.illg.gateway.exception.GatewayException;
import io.illg.gateway.exception.ProviderExceptionMapper;
import io.illg.gateway.routing.LlmProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Thin adapter that translates our OpenAI-shaped DTOs into Spring AI {@link Prompt}s,
 * calls the {@link OpenAiChatModel}, and maps the result back to our DTOs.
 *
 * <p>Both sync ({@link #complete}) and streaming ({@link #stream}) are supported.
 * The streaming path returns a {@link Flux} of {@link ChatChunk}s that the controller
 * serialises to individual SSE {@code data:} lines.
 */
@Service
public class OpenAiProvider implements LlmProvider {

    private static final Logger log = LoggerFactory.getLogger(OpenAiProvider.class);

    private final OpenAiChatModel chatModel;
    private final ProviderExceptionMapper exceptionMapper;

    public OpenAiProvider(OpenAiChatModel chatModel, ProviderExceptionMapper exceptionMapper) {
        this.chatModel = chatModel;
        this.exceptionMapper = exceptionMapper;
    }

    // ── LlmProvider contract ───────────────────────────────────────────────────

    @Override
    public String name() { return "openai"; }

    @Override
    public boolean supports(String model) {
        if (model == null) return false;
        String m = model.toLowerCase();
        return m.startsWith("gpt-") || m.startsWith("o1-") || m.startsWith("o3-")
               || m.startsWith("chatgpt-");
    }

    // ── Non-streaming ──────────────────────────────────────────────────────────

    @Override
    public ChatCompletionResponse complete(ChatCompletionRequest req) {
        log.debug("sync call model={} messages={}", req.model(), req.messages().size());
        try {
            ChatResponse aiResponse = chatModel.call(buildPrompt(req));
            return mapResponse(aiResponse, req.model());
        } catch (GatewayException ge) {
            throw ge;  // already typed — pass through
        } catch (Exception ex) {
            throw exceptionMapper.map(name(), req.model(), ex);
        }
    }

    // ── Streaming ──────────────────────────────────────────────────────────────

    @Override
    public Flux<ChatChunk> stream(ChatCompletionRequest req) {
        log.debug("stream call model={} messages={}", req.model(), req.messages().size());
        String chunkId = generateId();
        long created = Instant.now().getEpochSecond();
        return chatModel.stream(buildPrompt(req))
                .map(aiChunk -> mapChunk(aiChunk, req.model(), chunkId, created))
                .onErrorMap(ex -> !(ex instanceof GatewayException),
                        ex -> exceptionMapper.map(name(), req.model(), ex))
                .doOnError(ex -> log.error("streaming error model={}", req.model(), ex));
    }

    // ── Helpers ────────────────────────────────────────────────────────────────

    private Prompt buildPrompt(ChatCompletionRequest req) {
        List<Message> messages = req.messages().stream()
                .map(this::toAiMessage)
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

    private Message toAiMessage(ChatMessage msg) {
        return switch (msg.role()) {
            case "system"    -> new SystemMessage(msg.content());
            case "assistant" -> new AssistantMessage(msg.content());
            default          -> new UserMessage(msg.content());   // "user" or unknown
        };
    }

    private ChatCompletionResponse mapResponse(ChatResponse aiResponse, String model) {
        Generation generation = aiResponse.getResult();

        String content = Optional.ofNullable(generation)
                .map(Generation::getOutput)
                .map(AssistantMessage::getText)
                .orElse("");

        String finishReason = extractFinishReason(generation);

        var choice = new ChatChoice(0, new ChatMessage("assistant", content), finishReason);

        // Usage — OpenAI returns this for all sync responses; null-guard retained for safety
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

    private ChatChunk mapChunk(ChatResponse aiChunk, String model, String id, long created) {
        Generation result = aiChunk.getResult();

        String content = Optional.ofNullable(result)
                .map(Generation::getOutput)
                .map(AssistantMessage::getText)
                .orElse(null);

        String finishReason = extractFinishReason(result);

        // delta: always include role "assistant" (OpenAI clients accumulate it safely)
        var delta  = new ChatMessage("assistant", content);
        var choice = new ChatChoiceDelta(0, delta, finishReason);

        return new ChatChunk(id, "chat.completion.chunk", created, model, List.of(choice));
    }

    private static String extractFinishReason(Generation generation) {
        return Optional.ofNullable(generation)
                .map(Generation::getMetadata)
                .map(ChatGenerationMetadata::getFinishReason)
                .map(String::toLowerCase)
                .filter(s -> !s.isBlank())
                .orElse(null);
    }

    private static String generateId() {
        return "chatcmpl-" + UUID.randomUUID().toString().replace("-", "");
    }
}
