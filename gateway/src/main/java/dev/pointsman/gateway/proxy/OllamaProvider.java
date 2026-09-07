package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatChoiceDelta;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.EmbeddingsRequest;
import dev.pointsman.gateway.api.dto.EmbeddingsResponse;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.routing.EmbeddingProvider;
import dev.pointsman.gateway.routing.LlmProvider;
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
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.OllamaEmbeddingModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.ai.ollama.api.OllamaEmbeddingOptions;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * LLM provider adapter for locally-served Ollama models.
 *
 * <p>Routes requests whose model names match open-source model families:
 * {@code llama*}, {@code mistral*}, {@code phi*}, {@code gemma*}, {@code qwen*},
 * {@code deepseek*}, {@code codellama*}.
 *
 * <p>Ollama uses {@code num_predict} (not {@code max_tokens}) for the response-length
 * limit. If the caller supplies {@code max_tokens}, it is forwarded as {@code num_predict}.
 *
 * <p>The embeddings verb ({@link EmbeddingProvider#embed}) goes to {@code /api/embed} over the
 * SAME {@link OllamaApi} bean the chat model uses. Ollama's embed request has no field for
 * {@code dimensions} or {@code user}, so those pass-throughs have nowhere to land here and are
 * dropped; the model name is the whole option set. Spring AI's Ollama embedding model carries
 * no retry template, so the one-attempt posture holds without configuration.
 */
@Service
public class OllamaProvider implements LlmProvider, EmbeddingProvider {

    private static final Logger log = LoggerFactory.getLogger(OllamaProvider.class);

    /** Models served by Ollama — prefix-matched, case-insensitive. */
    private static final List<String> OLLAMA_PREFIXES = List.of(
            "llama", "mistral", "phi", "gemma", "qwen", "deepseek",
            "codellama", "vicuna", "orca", "neural-chat", "stablelm"
    );

    private final OllamaChatModel chatModel;
    private final ProviderExceptionMapper exceptionMapper;
    private final OllamaEmbeddingModel embeddingModel;

    /** The wired shape: the chat model plus the shared {@link OllamaApi} it was built on. */
    @Autowired
    public OllamaProvider(OllamaChatModel chatModel, ProviderExceptionMapper exceptionMapper,
                          OllamaApi ollamaApi,
                          ObjectProvider<io.micrometer.observation.ObservationRegistry> observations) {
        this(chatModel, exceptionMapper, OllamaEmbeddingModel.builder()
                .ollamaApi(ollamaApi)
                .observationRegistry(observations.getIfAvailable(
                        () -> io.micrometer.observation.ObservationRegistry.NOOP))
                .build());
    }

    /** The pre-embeddings shape (existing chat fixtures): chat only. {@link #embed} refuses
     *  loudly on an adapter built this way rather than dereferencing a null model. */
    public OllamaProvider(OllamaChatModel chatModel, ProviderExceptionMapper exceptionMapper) {
        this(chatModel, exceptionMapper, (OllamaEmbeddingModel) null);
    }

    /** The test seam: a prebuilt embedding model (pointed at a stub), the chat model optional. */
    OllamaProvider(OllamaChatModel chatModel, ProviderExceptionMapper exceptionMapper,
                   OllamaEmbeddingModel embeddingModel) {
        this.chatModel = chatModel;
        this.exceptionMapper = exceptionMapper;
        this.embeddingModel = embeddingModel;
    }

    // ── Embeddings ─────────────────────────────────────────────────────────────

    @Override
    public EmbeddingsResponse embed(EmbeddingsRequest req) {
        log.debug("embed call model={} inputs={}", req.model(), req.inputs().size());
        if (embeddingModel == null) {
            throw new IllegalStateException("OllamaProvider was built without an embedding model "
                    + "(the chat-only constructor); wire the OllamaApi to embed");
        }
        try {
            var aiResponse = embeddingModel.call(EmbeddingDtoMapper.springAiRequest(req,
                    OllamaEmbeddingOptions.builder().model(req.model()).build()));
            return EmbeddingDtoMapper.mapResponse(aiResponse, req.model());
        } catch (GatewayException ge) {
            throw ge;
        } catch (Exception ex) {
            throw exceptionMapper.map(name(), req.model(), ex);
        }
    }

    // ── LlmProvider contract ───────────────────────────────────────────────────

    @Override
    public String name() { return "ollama"; }

    /** Text only (8.7): this mapper drops tool calls and image parts and answers in prose. A row
     *  declaring more is refused at the door and stripped by the reader until the port lands
     *  (filed in docs/project/process/findings.md, Provider adapters). */
    @Override
    public dev.pointsman.gateway.registry.AdapterCapabilities capabilities() {
        return dev.pointsman.gateway.registry.AdapterCapabilities.textOnly();
    }

    @Override
    public boolean supports(String model) {
        if (model == null) return false;
        String m = model.toLowerCase();
        return OLLAMA_PREFIXES.stream().anyMatch(m::startsWith);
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
        long   created = Instant.now().getEpochSecond();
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

        OllamaChatOptions.Builder opts = OllamaChatOptions.builder()
                .model(req.model());

        // Ollama's equivalent of max_tokens is num_predict
        if (req.maxTokens() != null) {
            opts.numPredict(req.maxTokens());
        }
        if (req.temperature() != null) {
            opts.temperature(req.temperature());
        }

        return new Prompt(messages, opts.build());
    }

    private Message toAiMessage(ChatMessage msg) {
        // A null role takes the default branch (review slice 3): a switch on a null String throws,
        // the role is not validated at intake, and an unknown role has always read as a user turn.
        return switch (msg.role()) {
            case "system"       -> new SystemMessage(msg.content());
            case "assistant"    -> new AssistantMessage(msg.content());
            case null, default  -> new UserMessage(msg.content());
        };
    }

    private ChatCompletionResponse mapResponse(ChatResponse aiResponse, String model) {
        Generation generation = aiResponse.getResult();

        var choice = new ChatChoice(0,
                new ChatMessage("assistant", extractText(generation)),
                extractFinishReason(generation));

        // Ollama typically doesn't return token counts, but handle it if present
        Usage usage = null;
        if (aiResponse.getMetadata() != null && aiResponse.getMetadata().getUsage() != null) {
            usage = usageOf(aiResponse.getMetadata().getUsage());
        }

        return new ChatCompletionResponse(
                generateId(), "chat.completion", Instant.now().getEpochSecond(),
                model, List.of(choice), usage);
    }

    /** Ollama's eval counts as OpenAI-shaped usage; static package-private for the pin tests. */
    static Usage usageOf(org.springframework.ai.chat.metadata.Usage u) {
        int prompt     = u.getPromptTokens()     != null ? u.getPromptTokens()     : 0;
        int completion = u.getCompletionTokens() != null ? u.getCompletionTokens() : 0;
        return new Usage(prompt, completion, prompt + completion);
    }

    /**
     * Usage attaches ONLY on the finish-reason-bearing chunk (Ollama's {@code done} response
     * carries the eval counts and the done reason together): interim chunks stay usage-free so
     * the client wire shape matches OpenAI's, where usage rides exactly one final chunk.
     */
    static ChatChunk mapChunk(ChatResponse aiChunk, String model, String id, long created) {
        Generation result = aiChunk.getResult();
        String finishReason = extractFinishReason(result);
        var delta  = new ChatMessage("assistant", extractText(result));
        var choice = new ChatChoiceDelta(0, delta, finishReason);
        Usage usage = null;
        if (finishReason != null
                && aiChunk.getMetadata() != null && aiChunk.getMetadata().getUsage() != null
                && aiChunk.getMetadata().getUsage().getTotalTokens() != null
                && aiChunk.getMetadata().getUsage().getTotalTokens() > 0) {
            usage = usageOf(aiChunk.getMetadata().getUsage());
        }
        return new ChatChunk(id, "chat.completion.chunk", created, model, List.of(choice), usage);
    }

    private static String extractText(Generation g) {
        return Optional.ofNullable(g)
                .map(Generation::getOutput)
                .map(AssistantMessage::getText)
                .orElse("");
    }

    private static String extractFinishReason(Generation g) {
        return Optional.ofNullable(g)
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
