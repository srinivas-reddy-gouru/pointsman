package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.registry.QuirkSet;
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
    /** The read timeout bound to each synchronous send; null (the two-argument constructor) binds none. */
    private final java.util.function.Supplier<java.time.Duration> readTimeout;

    public OpenAiProvider(OpenAiChatModel chatModel, ProviderExceptionMapper exceptionMapper) {
        this(chatModel, exceptionMapper, () -> null);
    }

    /**
     * Successor of gb3: the synchronous send honours the configured provider read timeout - the {@code openai} registry
     * row's {@code timeout_ms} when set (the explicit override, read from the live registry at each send), else
     * {@code pointsman.providers.default-timeout-ms} - the rule {@link DynamicChatModelCache#readTimeoutFor} applies to
     * registry-row providers. Streaming keeps its own deadlines (first chunk, idle, SSE total) and is not bound here.
     */
    @org.springframework.beans.factory.annotation.Autowired
    public OpenAiProvider(OpenAiChatModel chatModel, ProviderExceptionMapper exceptionMapper,
                          org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.registry.ModelRegistry> registry,
                          @org.springframework.beans.factory.annotation.Value("${pointsman.providers.default-timeout-ms:60000}") long defaultTimeoutMs) {
        this(chatModel, exceptionMapper, () -> readTimeoutFor(registry.getIfAvailable(), defaultTimeoutMs));
    }

    OpenAiProvider(OpenAiChatModel chatModel, ProviderExceptionMapper exceptionMapper,
                   java.util.function.Supplier<java.time.Duration> readTimeout) {
        this.chatModel = chatModel;
        this.exceptionMapper = exceptionMapper;
        this.readTimeout = readTimeout;
    }

    /** The row's own timeout_ms when the {@code openai} row sets one, else the configured default. */
    static java.time.Duration readTimeoutFor(dev.pointsman.gateway.registry.ModelRegistry registry, long defaultTimeoutMs) {
        Integer row = null;
        if (registry != null && registry.snapshot() != null && registry.snapshot().providers() != null) {
            var entry = registry.snapshot().providers().get("openai");
            row = entry == null ? null : entry.timeoutMs();
        }
        return java.time.Duration.ofMillis(row != null ? row : defaultTimeoutMs);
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
        // Native usage trust (20 Oct 2026): the protocol's own dialect (reasoning inside completion), as the row-backed
        // adapter; the hooks reach this bean's clients through the Boot builders' customizers.
        NativeUsageCapture.Holder usageCapture =
                new NativeUsageCapture.Holder(NativeUsageCapture.Dialect.CHAT_REASONING_INCLUDED);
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

    /**
     * Streaming prompts always request {@code stream_options: {"include_usage": true}}, stated
     * here as a constant rather than read from anywhere. THE DECISION, because it has consequences
     * beyond this flag: a code-backed provider cannot be quirked (quirks parameterize the generic
     * row-backed adapter; this bean has no row and hardcodes the set below - DEFAULTS except for
     * stream usage, which is STREAM_OPTIONS where the default is NONE), and the general fixes -
     * threading row-read quirks into code beans, or migrating the code-backed vendors to rows -
     * are both real arcs, filed in docs/project/process/findings.md, not smuggled in behind one flag. This
     * adapter does not need either of them: a code adapter IS vendor knowledge written as code,
     * this vendor defines stream_options in its own API, and the gateway is the biller - usage on
     * streams is unconditionally wanted, never a per-deployment preference. Without it, every
     * streamed response through this bean ledgered 0 tokens and zero spend (the corpus finding:
     * 294 of 600 streamed responses carried no usage).
     */
    private static final QuirkSet STREAMING_QUIRKS = new QuirkSet(
            QuirkSet.MaxTokensField.MAX_TOKENS, QuirkSet.StreamUsage.STREAM_OPTIONS,
            QuirkSet.ReasoningField.NONE, QuirkSet.SystemRole.SYSTEM, null,
            QuirkSet.ErrorGrammar.OPENAI, QuirkSet.ReasoningTokens.INCLUDED_IN_COMPLETION);

    @Override
    public Flux<ChatChunk> stream(ChatCompletionRequest req) {
        log.debug("stream call model={} messages={}", req.model(), req.messages().size());
        String chunkId = generateId();
        long created = Instant.now().getEpochSecond();
        NativeUsageCapture.Holder usageCapture =
                new NativeUsageCapture.Holder(NativeUsageCapture.Dialect.CHAT_REASONING_INCLUDED);
        return NativeUsageCapture.withStream(usageCapture,
                        chatModel.stream(OpenAiDtoMapper.buildPrompt(req, STREAMING_QUIRKS, true)))
                .map(aiChunk -> NativeUsageCapture.mark(mapChunk(aiChunk, req.model(), chunkId, created),
                        usageCapture, name()))
                .onErrorMap(ex -> !(ex instanceof GatewayException),
                        ex -> exceptionMapper.map(name(), req.model(), ex))
                .doOnError(ex -> log.error("streaming error model={}: {}", req.model(), dev.pointsman.gateway.exception.ProviderErrorSummary.of(ex)));   // inv. 5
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
