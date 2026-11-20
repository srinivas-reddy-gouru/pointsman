package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatChoiceDelta;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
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
import org.springframework.ai.ollama.api.OllamaChatOptions;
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
 */
@Service
public class OllamaProvider implements LlmProvider {

    private static final Logger log = LoggerFactory.getLogger(OllamaProvider.class);

    /** Models served by Ollama — prefix-matched, case-insensitive. */
    private static final List<String> OLLAMA_PREFIXES = List.of(
            "llama", "mistral", "phi", "gemma", "qwen", "deepseek",
            "codellama", "vicuna", "orca", "neural-chat", "stablelm"
    );

    private final OllamaChatModel chatModel;
    private final ProviderExceptionMapper exceptionMapper;

    private final java.util.function.Supplier<java.time.Duration> readTimeout;

    public OllamaProvider(OllamaChatModel chatModel, ProviderExceptionMapper exceptionMapper) {
        this(chatModel, exceptionMapper, () -> java.time.Duration.ofSeconds(60));
    }

    /** The provider row overrides the configured default for this adapter's synchronous sends only. */
    @org.springframework.beans.factory.annotation.Autowired
    public OllamaProvider(OllamaChatModel chatModel, ProviderExceptionMapper exceptionMapper,
            org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.registry.ModelRegistry> registry,
            @org.springframework.beans.factory.annotation.Value("${pointsman.providers.default-timeout-ms:60000}") long defaultTimeoutMs) {
        this(chatModel, exceptionMapper,
                () -> ProviderReadTimeout.forProvider(registry.getIfAvailable(), "ollama", defaultTimeoutMs));
    }

    OllamaProvider(OllamaChatModel chatModel, ProviderExceptionMapper exceptionMapper,
            java.util.function.Supplier<java.time.Duration> readTimeout) {
        this.chatModel = chatModel;
        this.exceptionMapper = exceptionMapper;
        this.readTimeout = readTimeout;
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
        // N4 / PF-AO-1 (trust completion, 20 Oct 2026): Ollama's raw body is checked like every other adapter's - its
        // serving identity against the attempt's accepted ids, its counts for validity - before the SDK maps it.
        NativeUsageCapture.Holder usageCapture = new NativeUsageCapture.Holder(NativeUsageCapture.Dialect.OLLAMA);
        try {
            Prompt prompt = buildPrompt(req);
            java.time.Duration timeout = readTimeout.get();
            ChatResponse aiResponse = NativeUsageCapture.withSync(usageCapture,
                    () -> ProviderReadTimeout.withSync(timeout, () -> chatModel.call(prompt)));
            return NativeUsageCapture.mark(mapResponse(aiResponse, req.model()), usageCapture, name());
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
        NativeUsageCapture.Holder usageCapture = new NativeUsageCapture.Holder(NativeUsageCapture.Dialect.OLLAMA);
        return NativeUsageCapture.withStream(usageCapture, chatModel.stream(buildPrompt(req)))
                .map(aiChunk -> NativeUsageCapture.mark(mapChunk(aiChunk, req.model(), chunkId, created),
                        usageCapture, name()))
                .onErrorMap(ex -> !(ex instanceof GatewayException),
                        ex -> exceptionMapper.map(name(), req.model(), ex))
                .doOnError(ex -> log.error("streaming error model={}: {}", req.model(), dev.pointsman.gateway.exception.ProviderErrorSummary.of(ex)));   // inv. 5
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
        // R5: what this adapter can send, sent; what it cannot, refused by name (400), never dropped
        dev.pointsman.gateway.api.RequestControls.refuseUnsupported(req, "ollama", UNSUPPORTED_CONTROLS);
        java.util.List<String> stop = req.stopSequences();
        if (stop != null && !stop.isEmpty()) {
            opts.stop(stop);
        }
        if (req.topP() != null) {
            opts.topP(req.topP());
        }
        if (req.seed() != null) {
            opts.seed(req.seed());
        }
        if (req.presencePenalty() != null) {
            opts.presencePenalty(req.presencePenalty());
        }
        if (req.frequencyPenalty() != null) {
            opts.frequencyPenalty(req.frequencyPenalty());
        }

        return new Prompt(messages, opts.build());
    }

    /** The controls Ollama's options have no field for (ruling R5): refused, not dropped. */
    public static final java.util.Set<String> UNSUPPORTED_CONTROLS = java.util.Set.of("logit_bias", "logprobs",
            "top_logprobs", "tools[].function.strict");

    @Override
    public java.util.Set<String> unsupportedRequestControls() {
        return UNSUPPORTED_CONTROLS;
    }

    private Message toAiMessage(ChatMessage msg) {
        // A null role is a user turn (review slice 3: a switch on a null String throws). Since the
        // September 2026 review (G07) developer is the instruction class, like system, and an
        // unknown role is refused rather than read as a user turn; the door refuses it first with
        // a 400 naming the role (MessageRoles), this is the adapter's own guarantee.
        return switch (msg.role()) {
            case "system", "developer" -> new SystemMessage(msg.content());
            case "assistant"           -> new AssistantMessage(msg.content());
            case "user", "tool"        -> new UserMessage(msg.content());
            case null                  -> new UserMessage(msg.content());   // no role at all: a user turn
            default -> throw new dev.pointsman.gateway.exception.UnknownMessageRoleException(msg.role());
        };
    }

    static ChatCompletionResponse mapResponse(ChatResponse aiResponse, String model) {
        Generation generation = aiResponse.getResult();

        var choice = new ChatChoice(0,
                new ChatMessage("assistant", extractText(generation)),
                extractFinishReason(generation));

        // Ollama typically doesn't return token counts, but handle it if present
        Usage usage = null;
        if (aiResponse.getMetadata() != null && aiResponse.getMetadata().getUsage() != null) {
            usage = usageOf(aiResponse.getMetadata().getUsage());
        }

        // The provider's own model claim, for the X-Provider-Model disclosure (the same rule as OpenAiDtoMapper: a
        // @JsonIgnore carrier, never the body). Campaign 61 found this path never set it, like the Anthropic one.
        String providerModel = aiResponse.getMetadata() != null
                && aiResponse.getMetadata().getModel() != null
                && !aiResponse.getMetadata().getModel().isBlank()
                ? aiResponse.getMetadata().getModel() : null;
        return new ChatCompletionResponse(
                generateId(), "chat.completion", Instant.now().getEpochSecond(),
                model, List.of(choice), usage).withProviderModel(providerModel);
    }

    /** Ollama's eval counts as OpenAI-shaped usage; static package-private for the pin tests. */
    static Usage usageOf(org.springframework.ai.chat.metadata.Usage u) {
        if (u == null || u instanceof org.springframework.ai.chat.metadata.EmptyUsage) return null;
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
