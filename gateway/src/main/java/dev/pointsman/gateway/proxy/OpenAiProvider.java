package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.routing.LlmProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.time.Instant;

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

    // ── Helpers — shared with the dynamic adapter via OpenAiDtoMapper ─────────

    private Prompt buildPrompt(ChatCompletionRequest req) {
        return OpenAiDtoMapper.buildPrompt(req);
    }

    private ChatCompletionResponse mapResponse(ChatResponse aiResponse, String model) {
        return OpenAiDtoMapper.mapResponse(aiResponse, model);
    }

    private ChatChunk mapChunk(ChatResponse aiChunk, String model, String id, long created) {
        return OpenAiDtoMapper.mapChunk(aiChunk, model, id, created);
    }

    private static String generateId() {
        return OpenAiDtoMapper.generateId();
    }
}
