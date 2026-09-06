package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.EmbeddingsRequest;
import dev.pointsman.gateway.api.dto.EmbeddingsResponse;
import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.registry.QuirkSet;
import dev.pointsman.gateway.routing.EmbeddingProvider;
import dev.pointsman.gateway.routing.LlmProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.retry.support.RetryTemplate;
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
 *
 * <p>The embeddings verb ({@link EmbeddingProvider#embed}) rides the SAME {@link OpenAiApi} the
 * autoconfigured chat model was built on - the {@code OpenAiApi} bean Spring AI publishes beside
 * it - so vectors and completions share one connection stack and one credential. The embedding
 * model is built here rather than autoconfigured because Spring AI's embedding
 * autoconfiguration is gated on {@code spring.ai.model.embedding} naming ONE vendor, and this
 * gateway serves several.
 */
@Service
public class OpenAiProvider implements LlmProvider, EmbeddingProvider {

    private static final Logger log = LoggerFactory.getLogger(OpenAiProvider.class);

    private final OpenAiChatModel chatModel;
    private final ProviderExceptionMapper exceptionMapper;
    private final OpenAiEmbeddingModel embeddingModel;

    /** The wired shape: the chat model, the shared {@link OpenAiApi} behind it, the ONE-attempt
     *  retry template ({@code spring.ai.retry.max-attempts: 1} - the gateway's Resilience4j layer
     *  owns retry policy), and the observation registry the chat model observes through. */
    @Autowired
    public OpenAiProvider(OpenAiChatModel chatModel, ProviderExceptionMapper exceptionMapper,
                          OpenAiApi openAiApi, RetryTemplate retryTemplate,
                          ObjectProvider<io.micrometer.observation.ObservationRegistry> observations) {
        this(chatModel, exceptionMapper, new OpenAiEmbeddingModel(openAiApi, MetadataMode.EMBED,
                OpenAiEmbeddingOptions.builder().build(), retryTemplate,
                observations.getIfAvailable(() -> io.micrometer.observation.ObservationRegistry.NOOP)));
    }

    /** The test seam: a prebuilt embedding model (pointed at a stub), the chat model optional. */
    OpenAiProvider(OpenAiChatModel chatModel, ProviderExceptionMapper exceptionMapper,
                   OpenAiEmbeddingModel embeddingModel) {
        this.chatModel = chatModel;
        this.exceptionMapper = exceptionMapper;
        this.embeddingModel = embeddingModel;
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
        return chatModel.stream(OpenAiDtoMapper.buildPrompt(req, STREAMING_QUIRKS, true))
                .map(aiChunk -> mapChunk(aiChunk, req.model(), chunkId, created))
                .onErrorMap(ex -> !(ex instanceof GatewayException),
                        ex -> exceptionMapper.map(name(), req.model(), ex))
                .doOnError(ex -> log.error("streaming error model={}", req.model(), ex));
    }

    // ── Embeddings ─────────────────────────────────────────────────────────────

    @Override
    public EmbeddingsResponse embed(EmbeddingsRequest req) {
        log.debug("embed call model={} inputs={}", req.model(), req.inputs().size());
        try {
            EmbeddingResponse aiResponse = embeddingModel.call(
                    EmbeddingDtoMapper.springAiRequest(req, EmbeddingDtoMapper.openAiOptions(req)));
            return EmbeddingDtoMapper.mapResponse(aiResponse, req.model());
        } catch (GatewayException ge) {
            throw ge;
        } catch (Exception ex) {
            throw exceptionMapper.map(name(), req.model(), ex);
        }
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
