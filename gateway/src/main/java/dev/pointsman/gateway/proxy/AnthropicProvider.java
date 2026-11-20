package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatChoiceDelta;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import org.springframework.ai.anthropic.api.AnthropicApi;
import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.routing.LlmProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * LLM provider adapter for Anthropic Claude models.
 *
 * <p>Routes all {@code claude-*} model requests. When used as a fallback provider
 * (i.e., the original request targeted another provider), the {@link ModelRouter}
 * substitutes a default Claude model so the request is well-formed.
 *
 * <p>Anthropic's API <em>requires</em> {@code max_tokens}; if the caller omits it
 * we default to the admission estimator's default output size (one number, both sides).
 */
@Service
public class AnthropicProvider implements LlmProvider {

    private static final Logger log    = LoggerFactory.getLogger(AnthropicProvider.class);
    /**
     * THE OUTPUT CAP THE GATEWAY SENDS WHEN THE CALLER SENT NONE IS THE NUMBER ADMISSION RESERVED.
     * Anthropic requires {@code max_tokens}; this adapter used to fill it with its own constant
     * (4096) while {@code TokenEstimator} reserved its own default (512) for the identical request,
     * so a tenant near its token ceiling was admitted on 512 and allowed to consume 4096 - an
     * eightfold disagreement in the direction that over-admits, and the reservation is the thing
     * that decides admission. One number now, the estimator's, and this class reads it rather
     * than restating it, so the two cannot drift again. RULED toward the reservation side: the
     * gateway sends what it reserved rather than reserving what a smaller default would allow,
     * because the recorded rationale for the estimator ("over-estimating is the safe direction
     * for an admission gate") is a statement about admission, and shrinking what Anthropic may
     * answer would change what callers GET rather than what is reserved. The other adapters send
     * no cap when the caller sends none and the provider's own maximum applies; the reservation
     * is an under-estimate there too, corrected by the post-call reconcile, as it always was.
     */
    private final int defaultOutputTokens;

    private final AnthropicChatModel chatModel;
    private final ProviderExceptionMapper exceptionMapper;

    private final java.util.function.Supplier<java.time.Duration> readTimeout;

    public AnthropicProvider(AnthropicChatModel chatModel, ProviderExceptionMapper exceptionMapper,
                             dev.pointsman.gateway.ratelimit.TokenEstimator estimator) {
        this(chatModel, exceptionMapper, estimator, () -> java.time.Duration.ofSeconds(60));
    }

    /** The provider row overrides the configured default for this adapter's synchronous sends only. */
    @org.springframework.beans.factory.annotation.Autowired
    public AnthropicProvider(AnthropicChatModel chatModel, ProviderExceptionMapper exceptionMapper,
                             dev.pointsman.gateway.ratelimit.TokenEstimator estimator,
            org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.registry.ModelRegistry> registry,
            @org.springframework.beans.factory.annotation.Value("${pointsman.providers.default-timeout-ms:60000}") long defaultTimeoutMs) {
        this(chatModel, exceptionMapper, estimator,
                () -> ProviderReadTimeout.forProvider(registry.getIfAvailable(), "anthropic", defaultTimeoutMs));
    }

    AnthropicProvider(AnthropicChatModel chatModel, ProviderExceptionMapper exceptionMapper,
                             dev.pointsman.gateway.ratelimit.TokenEstimator estimator,
            java.util.function.Supplier<java.time.Duration> readTimeout) {
        this.chatModel = chatModel;
        this.exceptionMapper = exceptionMapper;
        this.defaultOutputTokens = estimator.defaultOutputTokens();
        this.readTimeout = readTimeout;
    }

    /** The cap sent when the caller omits {@code max_tokens}: exactly what admission reserved. */
    public int defaultMaxTokens() {
        return defaultOutputTokens;
    }

    // ── LlmProvider contract ───────────────────────────────────────────────────

    @Override
    public String name() { return "anthropic"; }

    /** Text only (8.7): this mapper drops tool calls and image parts and answers in prose. A row
     *  declaring more is refused at the door and stripped by the reader until the port lands
     *  (filed in docs/project/process/findings.md, Provider adapters). */
    @Override
    public dev.pointsman.gateway.registry.AdapterCapabilities capabilities() {
        return dev.pointsman.gateway.registry.AdapterCapabilities.textOnly();
    }

    @Override
    public boolean supports(String model) {
        return model != null && model.toLowerCase().startsWith("claude-");
    }

    private io.micrometer.core.instrument.MeterRegistry meters;

    @org.springframework.beans.factory.annotation.Autowired
    void setMeters(io.micrometer.core.instrument.MeterRegistry meters) { this.meters = meters; }

    private void observeStop(ChatResponse response) {
        if (meters == null) return;
        String raw = rawStopReason(response);   // wherever the SDK put it, as the mapping reads it (PB1)
        if ("max_tokens".equals(raw) || "model_context_window_exceeded".equals(raw))
            meters.counter("gateway.provider.truncations", "provider", "anthropic", "reason", raw).increment();
    }

    // ── Non-streaming ──────────────────────────────────────────────────────────

    @Override
    public ChatCompletionResponse complete(ChatCompletionRequest req) {
        log.debug("sync call model={} messages={}", req.model(), req.messages().size());
        // Native usage trust (20 Oct 2026): the raw Messages usage (with the cache-creation split the SDK drops) is
        // validated before the SDK maps it; an untrusted one is marked here and floored at settlement.
        NativeUsageCapture.Holder usageCapture = new NativeUsageCapture.Holder(NativeUsageCapture.Dialect.MESSAGES);
        try {
            Prompt prompt = buildPrompt(req);
            java.time.Duration timeout = readTimeout.get();
            ChatResponse aiResponse = NativeUsageCapture.withSync(usageCapture,
                    () -> ProviderReadTimeout.withSync(timeout, () -> chatModel.call(prompt)));
            observeStop(aiResponse);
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
        NativeUsageCapture.Holder usageCapture = new NativeUsageCapture.Holder(NativeUsageCapture.Dialect.MESSAGES);
        return NativeUsageCapture.withStream(usageCapture, chatModel.stream(buildPrompt(req)))
                .doOnNext(this::observeStop)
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

        AnthropicChatOptions.Builder opts = AnthropicChatOptions.builder()
                .model(req.model())
                // Anthropic requires max_tokens; the caller's value, else the number admission
                // reserved for this request (one source, see the field's javadoc)
                .maxTokens(req.maxTokens() != null ? req.maxTokens() : defaultOutputTokens);

        if (req.temperature() != null) {
            opts.temperature(req.temperature());
        }
        // R5: what this adapter can send, sent; what it cannot, refused by name (400), never dropped
        dev.pointsman.gateway.api.RequestControls.refuseUnsupported(req, "anthropic", UNSUPPORTED_CONTROLS);
        java.util.List<String> stop = req.stopSequences();
        if (stop != null && !stop.isEmpty()) {
            opts.stopSequences(stop);
        }
        if (req.topP() != null) {
            opts.topP(req.topP());
        }

        return new Prompt(messages, opts.build());
    }

    /** The controls Anthropic's message API has no field for (ruling R5): refused, not dropped. */
    public static final java.util.Set<String> UNSUPPORTED_CONTROLS = java.util.Set.of("seed", "presence_penalty",
            "frequency_penalty", "logit_bias", "logprobs", "top_logprobs", "tools[].function.strict");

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
        String content      = answerText(aiResponse);
        String finishReason = mapStopReason(rawStopReason(aiResponse));

        var choice = new ChatChoice(0, new ChatMessage("assistant", content), finishReason);

        Usage usage = null;
        if (aiResponse.getMetadata() != null && aiResponse.getMetadata().getUsage() != null) {
            usage = usageOf(aiResponse.getMetadata().getUsage());
        }

        // The provider's own model claim, for the X-Provider-Model disclosure (the same rule as OpenAiDtoMapper: a
        // @JsonIgnore carrier, never the body). Campaign 61 found this path never set it, so no Claude answer could be
        // tied to the model that served it.
        String providerModel = aiResponse.getMetadata() != null
                && aiResponse.getMetadata().getModel() != null
                && !aiResponse.getMetadata().getModel().isBlank()
                ? aiResponse.getMetadata().getModel() : null;
        return new ChatCompletionResponse(
                generateId(), "chat.completion", Instant.now().getEpochSecond(),
                model, List.of(choice), usage).withProviderModel(providerModel);
    }


    /**
     * Token usage WITH the prompt-cache breakdown, and the one place a reported number changes.
     *
     * <p><b>What was wrong.</b> {@code AnthropicChatModel.getDefaultUsage} builds
     * {@code new DefaultUsage(inputTokens, outputTokens, inputTokens + outputTokens, usage)} —
     * {@code promptTokens} is {@code input_tokens} ALONE. Anthropic reports
     * {@code cache_read_input_tokens} and {@code cache_creation_input_tokens} as SEPARATE
     * top-level fields, so both buckets were missing from the total entirely. Not mispriced:
     * absent. Cache-heavy Anthropic traffic — the traffic prompt caching exists for — was
     * ledgered, budgeted and billed as though those tokens had never been sent.
     *
     * <p>That is the opposite direction from OpenAI, where cached tokens are inside
     * {@code prompt_tokens} and were merely overpriced. Same feature, two providers, errors of
     * opposite sign.
     *
     * <p><b>BEHAVIOUR CHANGE, ruled deliberately.</b> {@code prompt_tokens} now reports
     * {@code input + cache_read + cache_creation}, matching OpenAI's inclusive semantics. Exclusive
     * would have kept the wire stable while leaving {@code total_tokens} understating what
     * Anthropic billed — a caller reconciling against their invoice would get a number that does
     * not match and no indication why. A field meaning different things per provider is a worse
     * defect than a field that changes value once, in a gateway whose premise is one API across
     * providers. The old number remains available as {@code uncached_prompt_tokens}.
     */
    static Usage usageOf(org.springframework.ai.chat.metadata.Usage u) {
        if (u == null || u instanceof org.springframework.ai.chat.metadata.EmptyUsage) return null;
        int uncached   = u.getPromptTokens()     != null ? u.getPromptTokens()     : 0;
        int completion = u.getCompletionTokens() != null ? u.getCompletionTokens() : 0;

        Integer read = null;
        Integer write = null;
        if (u.getNativeUsage() instanceof AnthropicApi.Usage nativeUsage) {
            read  = nativeUsage.cacheReadInputTokens();
            write = nativeUsage.cacheCreationInputTokens();
        }
        int readCount  = read  == null ? 0 : Math.max(0, read);
        int writeCount = write == null ? 0 : Math.max(0, write);
        if (readCount == 0 && writeCount == 0) {
            // No caching on this call: the reported numbers are exactly what they always were.
            return new Usage(uncached, completion, uncached + completion);
        }
        int prompt = uncached + readCount + writeCount;
        return new Usage(prompt, completion, prompt + completion, uncached, readCount, writeCount);
    }

    /**
     * Static package-private like {@link #usageOf} and for the same reason: the mapping is pure
     * and the pin tests drive it directly. Usage attaches ONLY on the finish-reason-bearing chunk
     * (Anthropic's {@code message_delta} carries the final counts and the stop reason on the same
     * event): interim chunks stay usage-free so the client wire shape matches OpenAI's, where
     * usage rides exactly one final chunk. Mapped through {@link #usageOf}, so the prompt-cache
     * buckets and the inclusive prompt_tokens normalization apply to streams exactly as to sync.
     */
    static ChatChunk mapChunk(ChatResponse aiChunk, String model, String id, long created) {
        String finishReason = mapStopReason(rawStopReason(aiChunk));
        var delta  = new ChatMessage("assistant", answerText(aiChunk));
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

    /** The key under which Spring AI 1.1.8 keeps the typed native Messages response (sync) or stream event. */
    static final String NATIVE_RESPONSE = "anthropic-response";
    /** Per-block properties Spring AI 1.1.8 puts on a reasoning block's generation: thinking, redacted. */
    private static final String THINKING_SIGNATURE = "signature";
    private static final String REDACTED_DATA = "data";
    /** StreamHelper's event-type name for {@code message_delta}, which carries no content of its own. */
    private static final String MESSAGE_DELTA_EVENT = AnthropicApi.EventType.MESSAGE_DELTA.name();

    /**
     * THE ANSWER IS EVERY TEXT BLOCK IN ORDER, AND ONLY TEXT BLOCKS (PB1, 19 October 2026).
     *
     * <p><b>What was wrong.</b> Spring AI 1.1.8's {@code AnthropicChatModel.toChatResponse} turns EACH
     * native content block into its own {@code Generation}, in the provider's order: a text block, a
     * thinking block (its text is the reasoning, with a {@code signature} property) or a redacted
     * thinking block (no text, a {@code data} property). This adapter read {@code getResult()}, the
     * FIRST generation, so a thinking-first answer returned the reasoning as the answer, a
     * redacted-first answer returned nothing, a second text block was dropped, and every thinking
     * delta of a stream was written into {@code content}. Found through the actual gateway on native
     * fixtures (the actual-gateway wire check, PB-1: 8 cells over both Claude models).
     *
     * <p><b>The discriminator is the block's TYPE, never its words.</b> The SDK keeps the typed native
     * response, or for a stream the typed event, under {@link #NATIVE_RESPONSE}. Its blocks are named
     * TEXT / TEXT_DELTA (answer), THINKING / THINKING_DELTA / SIGNATURE_DELTA / REDACTED_THINKING
     * (reasoning) or TOOL_USE, and only the two text types are answer. A response that does not carry
     * it (one built by hand, not by the SDK) falls back to the SDK's per-block properties: a generation
     * carrying a {@code signature} or {@code data} key came from a reasoning block. Both rules were
     * read from the pinned 1.1.8 source and are pinned through a real {@code AnthropicChatModel} on
     * native bytes ({@code AnthropicAnswerBlocksTest}).
     *
     * <p>A stream's {@code message_delta} contributes no text: the SDK's {@code StreamHelper} re-sends
     * the previous event's blocks on it, so an upstream that skipped {@code content_block_stop} would
     * otherwise repeat its last delta. Its finish reason and usage are still read (they are not
     * content), so filtering never makes the terminal event disappear.
     */
    static String answerText(ChatResponse response) {
        if (response == null) return "";
        Object nativeResponse = response.getMetadata() == null ? null : response.getMetadata().get(NATIVE_RESPONSE);
        StringBuilder answer = new StringBuilder();
        if (nativeResponse instanceof AnthropicApi.ChatCompletionResponse typed) {
            if (MESSAGE_DELTA_EVENT.equals(typed.type()) || typed.content() == null) return "";
            for (AnthropicApi.ContentBlock block : typed.content()) {
                if ((block.type() == AnthropicApi.ContentBlock.Type.TEXT
                        || block.type() == AnthropicApi.ContentBlock.Type.TEXT_DELTA) && block.text() != null) {
                    answer.append(block.text());
                }
            }
            return answer.toString();
        }
        for (Generation g : response.getResults()) {
            AssistantMessage out = g == null ? null : g.getOutput();
            if (out == null || out.getText() == null) continue;
            if (out.getMetadata().containsKey(THINKING_SIGNATURE) || out.getMetadata().containsKey(REDACTED_DATA)) continue;
            answer.append(out.getText());
        }
        return answer.toString();
    }

    /**
     * The provider's raw stop reason for this response or stream event, from whichever generation
     * carries it - never from the first ANSWER block, which a reasoning-only or truncated response
     * does not have. The SDK stamps the response's stop reason on every generation it builds and adds
     * an empty one when the response has none, so a finished response always yields it here.
     */
    private static String rawStopReason(ChatResponse response) {
        if (response == null) return null;
        for (Generation g : response.getResults()) {
            String raw = g == null || g.getMetadata() == null ? null : g.getMetadata().getFinishReason();
            if (raw != null && !raw.isBlank()) return raw;
        }
        return null;
    }

    /**
     * Normalises Anthropic's native {@code stop_reason} values to the OpenAI-compatible
     * equivalents so that any OpenAI client can parse {@code finish_reason} without
     * knowing which underlying provider served the request.
     *
     * <pre>
     * Anthropic         →  OpenAI
     * ──────────────────────────────
     * "end_turn"        →  "stop"        (natural completion)
     * "stop_sequence"   →  "stop"        (hit a stop sequence)
     * "max_tokens"      →  "length"      (token budget exhausted)
     * "tool_use"        →  "tool_calls"  (model invoked a tool — future)
     * "model_context_window_exceeded" → "length"   (the window ran out mid-answer)
     * </pre>
     *
     * <p>The last one was added by the September 2026 review's token-accounting round, and it is
     * the counterpart to making {@code provider-compatible} the default context policy. That
     * policy lets a request through when the model's row declares the provider TRUNCATEs at the
     * window instead of refusing, which is only defensible if the truncation is then reported in
     * a shape the caller understands. It used to fall through the default branch and reach an
     * OpenAI-shaped client verbatim, where it is not a legal {@code finish_reason} value: a
     * client switching on {@code "length"} read a truncated answer as a complete one.
     *
     * <p>Anthropic itself calls this truncation, so {@code length} is the honest translation and
     * not a convenience. The two truncations are deliberately indistinguishable to the caller:
     * the remedy for both is the same, and a caller cannot act differently on them. What that
     * costs, stated because it is a real loss: the usage ledger records the MAPPED reason, so a
     * {@code length} row no longer says which of the two it was, and only the debug line below
     * distinguishes them. A counter would be the fix and this adapter has no MeterRegistry to
     * hang one on; filed rather than half-done. An unmapped reason is still passed through
     * verbatim rather than guessed at.
     */
    private static String mapStopReason(String stopReason) {
        String raw = Optional.ofNullable(stopReason)
                .map(String::toLowerCase)
                .filter(s -> !s.isBlank())
                .orElse(null);

        if (raw == null) return null;

        return switch (raw) {
            case "end_turn", "stop_sequence" -> "stop";
            case "max_tokens"                -> "length";
            case "model_context_window_exceeded" -> {
                log.debug("provider truncated at the context window (Anthropic stop_reason="
                        + "model_context_window_exceeded); reported to the caller as finish_reason=length");
                yield "length";
            }
            case "tool_use"                  -> "tool_calls";
            default                          -> raw;
        };
    }

    private static String generateId() {
        return "chatcmpl-" + UUID.randomUUID().toString().replace("-", "");
    }
}
