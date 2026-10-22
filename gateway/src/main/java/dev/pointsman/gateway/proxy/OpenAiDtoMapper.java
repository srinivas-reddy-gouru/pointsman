package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatChoiceDelta;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.ContentPart;
import dev.pointsman.gateway.api.dto.FunctionCall;
import dev.pointsman.gateway.api.dto.FunctionDefinition;
import dev.pointsman.gateway.api.dto.ToolCall;
import dev.pointsman.gateway.api.dto.ToolDefinition;
import dev.pointsman.gateway.registry.QuirkSet;
import dev.pointsman.gateway.api.dto.Usage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.content.Media;
import org.springframework.util.MimeType;
import org.springframework.util.MimeTypeUtils;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The OpenAI-shaped DTO ⇄ Spring AI translation, extracted from {@link OpenAiProvider} verbatim so
 * the dynamic row-parameterized adapter ({@link OpenAiCompatibleProvider}) shares one mapping with
 * the code-backed bean — identical wire behavior, one place to fix it.
 */
final class OpenAiDtoMapper {

    /** Converts the tool schema JsonNode to the Map shape Spring AI's Function wants. Structure
     *  only - no schema interpretation, because the gateway does not read the caller's schema. */
    private static final ObjectMapper SCHEMA_MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() { };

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
        return buildPrompt(req, quirks, streaming, null);
    }

    /**
     * As above, plus the model row's fixed {@code reasoning_effort} (campaign 71, {@code GenerationControls}). Null
     * sends nothing: the provider default, exactly the previous behaviour. Only registry rows pass a value.
     */
    static Prompt buildPrompt(ChatCompletionRequest req, QuirkSet quirks, boolean streaming, String reasoningEffort) {
        return buildPrompt(req, quirks, streaming, reasoningEffort, null);
    }

    /** A validated model-row thinking mode is flattened into the provider's native JSON body. */
    static Prompt buildPrompt(ChatCompletionRequest req, QuirkSet quirks, boolean streaming,
                              String reasoningEffort, String thinkingMode) {
        if (thinkingMode != null && reasoningEffort != null) {
            throw new IllegalArgumentException("thinking_mode and reasoning_effort cannot coexist");
        }
        List<ChatMessage> source = quirks.systemRole() == QuirkSet.SystemRole.PREPEND_USER
                ? QuirkTransforms.foldSystemIntoFirstUser(req.messages())
                : req.messages();
        List<Message> messages = source.stream()
                .map(OpenAiDtoMapper::toAiMessage)
                .toList();

        OpenAiChatOptions.Builder optBuilder = OpenAiChatOptions.builder()
                .model(req.model())
                // ─── THE RULING: THE GATEWAY FORWARDS TOOLS, IT NEVER EXECUTES THEM ───
                // Set explicitly, and NEVER left to the default, because the default is the
                // dangerous one: ToolCallingChatOptions.DEFAULT_TOOL_EXECUTION_ENABLED is TRUE in
                // 1.1.0, and DefaultToolExecutionEligibilityPredicate reads
                // `isInternalToolExecutionEnabled(options) && chatResponse.hasToolCalls()`. Unset
                // means enabled: the first provider response carrying tool_calls would send the
                // gateway into toolCallingManager.executeToolCalls() instead of returning them.
                //
                // A gateway that runs its callers' tool definitions is a security incident, not a
                // feature - it would be acting on arbitrary caller-supplied function specs from
                // inside the gateway process, holding the gateway's network position and every
                // provider credential it has. The caller's tools belong to the caller; we are a
                // pipe. ToolExecutionForwardingTest pins this, so a default that flips in a minor
                // upgrade reddens a test instead of silently making this a tool executor.
                .internalToolExecutionEnabled(false);
        if (reasoningEffort != null) {
            optBuilder.reasoningEffort(reasoningEffort);
        }
        if (thinkingMode != null) {
            if (!dev.pointsman.gateway.registry.GenerationControls.validThinkingMode(thinkingMode)) {
                throw new IllegalArgumentException("invalid thinking_mode");
            }
            optBuilder.extraBody(Map.of("thinking", Map.of("type", thinkingMode)));
        }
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

        // Tool pass-through. These ride the options and reach the wire through
        // OpenAiChatModel's ModelOptionsUtils.merge(requestOptions, request, ...). Note what is
        // deliberately NOT set: toolCallbacks and toolNames stay empty, so the model's
        // resolveToolDefinitions() finds nothing and never rewrites the tools array we put here.
        // Registering a callback is what would make a tool executable; we register none.
        if (req.tools() != null) {
            optBuilder.tools(req.tools().stream().map(OpenAiDtoMapper::toFunctionTool).toList());
        }
        if (req.toolChoice() != null) {
            // The builder takes Object, so the raw JsonNode from the DTO goes straight on with no
            // conversion and no union type to model - commit 2's reasoning, tested here and
            // holding: "auto" stays a string, an object naming a function stays that object, and
            // a variant OpenAI adds later needs no code change to survive.
            optBuilder.toolChoice(req.toolChoice());
        }
        if (req.parallelToolCalls() != null) {
            optBuilder.parallelToolCalls(req.parallelToolCalls());
        }
        // R5 (September 2026 review): the sampling controls the OpenAI wire carries, forwarded
        // verbatim. This adapter honours every implemented control; the code-backed adapters
        // refuse what they cannot send (RequestControls.refuseUnsupported).
        java.util.List<String> stop = req.stopSequences();
        if (stop != null && !stop.isEmpty()) {
            optBuilder.stop(stop);
        }
        if (req.topP() != null) {
            optBuilder.topP(req.topP());
        }
        if (req.seed() != null) {
            optBuilder.seed(req.seed());
        }
        if (req.presencePenalty() != null) {
            optBuilder.presencePenalty(req.presencePenalty());
        }
        if (req.frequencyPenalty() != null) {
            optBuilder.frequencyPenalty(req.frequencyPenalty());
        }
        if (req.logitBias() != null && !req.logitBias().isEmpty()) {
            optBuilder.logitBias(req.logitBias());
        }
        if (req.logprobs() != null) {
            optBuilder.logprobs(req.logprobs());
        }
        if (req.topLogprobs() != null) {
            optBuilder.topLogprobs(req.topLogprobs());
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
        // G07 (September 2026 review): developer is the instruction class, like system - the
        // cache key and session affinity already treated it so, while this switch sent it as the
        // end user's text. The systemRole:developer quirk still rewrites the wire role for the
        // providers that want it. An unknown role is REFUSED, never demoted: silently reading an
        // unknown role as user is how the developer case stayed invisible. The door refuses it
        // first (MessageRoles, a 400 naming the role); this is the adapter's own guarantee. A null
        // role stays a user turn (review slice 3's ruling; NullRoleMessageTest).
        return switch (msg.role()) {
            case "system", "developer" -> new SystemMessage(msg.content());
            case "assistant"           -> toAssistantMessage(msg);
            case "tool"                -> toToolResponseMessage(msg);
            case "user"                -> toUserMessage(msg);
            case null                  -> toUserMessage(msg);   // no role at all: a user turn
            default -> throw new dev.pointsman.gateway.exception.UnknownMessageRoleException(msg.role());
        };
    }

    /**
     * An assistant turn, carrying its {@code tool_calls} when the client sent them back. This is
     * the SECOND turn of a tool conversation: the client replays the assistant message the gateway
     * emitted on the first, and dropping the calls here would hand the model a tool result with no
     * record of having requested it.
     */
    private static Message toAssistantMessage(ChatMessage msg) {
        if (msg.toolCalls() == null || msg.toolCalls().isEmpty()) {
            return new AssistantMessage(msg.content());
        }
        List<AssistantMessage.ToolCall> calls = msg.toolCalls().stream()
                .map(tc -> new AssistantMessage.ToolCall(
                        tc.id(),
                        tc.type() == null ? "function" : tc.type(),
                        tc.function() == null ? null : tc.function().name(),
                        tc.function() == null ? null : tc.function().arguments()))
                .toList();
        return AssistantMessage.builder().content(msg.content()).toolCalls(calls).build();
    }

    /**
     * A {@code tool}-role result. {@code tool_call_id} is the correlation the CLIENT owns and the
     * provider matches against the call it emitted, so it is carried verbatim rather than
     * regenerated. {@code name} is optional on the wire and passed through as-is.
     */
    private static Message toToolResponseMessage(ChatMessage msg) {
        return ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse(
                        msg.toolCallId(), msg.name(), msg.content())))
                .build();
    }

    /** DTO tool definition to Spring AI's wire type. Note the constructor's argument order:
     *  {@code (description, name, parameters, strict)} — description FIRST, which is easy to get
     *  backwards and produces a tool named after its own description if you do. */
    private static OpenAiApi.FunctionTool toFunctionTool(ToolDefinition tool) {
        FunctionDefinition fn = tool.function();
        Map<String, Object> parameters = fn == null || fn.parameters() == null
                ? null
                : SCHEMA_MAPPER.convertValue(fn.parameters(), MAP_TYPE);
        // Spring AI's Type enum has exactly one constant, FUNCTION, so a tool type this build has
        // never heard of CANNOT be forwarded through the typed API. Refusing by name beats the two
        // alternatives: silently rewriting it to "function" would make a pass-through lie about
        // what the caller asked for, and valueOf() would throw a message naming no value at all.
        String type = tool.type() == null ? "function" : tool.type();
        if (!"function".equalsIgnoreCase(type)) {
            throw new IllegalArgumentException("unsupported tool type '" + type
                    + "' - this gateway can forward only type 'function'");
        }
        return new OpenAiApi.FunctionTool(
                OpenAiApi.FunctionTool.Type.FUNCTION,
                new OpenAiApi.FunctionTool.Function(
                        fn == null ? null : fn.description(),
                        fn == null ? null : fn.name(),
                        parameters,
                        fn == null ? null : fn.strict()));   // R5: the caller's strictness, verbatim
    }


    /**
     * A user turn, carrying its images. Until this existed the mapper built
     * {@code new UserMessage(content)} and dropped {@link ChatMessage#contentParts()} entirely —
     * so the gateway ACCEPTED an image request, ROUTED it to a vision-capable model (the router
     * has always read {@code hasImage()}), and then sent the provider text only. The model
     * answered a question about a picture it was never shown.
     *
     * <p>That is the same accepts-but-does-not-honour shape the tool arc spent seven commits
     * removing, and it is the last one on the data plane.
     *
     * <h2>Two things about the transport, both verified against Spring AI 1.1.0 rather than assumed</h2>
     * <ul>
     *   <li>The URL crosses VERBATIM. {@code OpenAiChatModel.fromMediaData} returns a String
     *       payload unchanged, so an {@code https://} link stays a link and a {@code data:} URI
     *       stays inline — the gateway never fetches, re-encodes, or inlines the caller's image.</li>
     *   <li>The mime type is a BRANCH SELECTOR, not wire content.
     *       {@code OpenAiChatModel.mapToMediaContent} switches on it to choose audio / pdf /
     *       image_url, and only the URL string is serialised. So any {@code image/*} lands in the
     *       image_url branch; the value is never sent.</li>
     * </ul>
     *
     * <p><b>Known gap, stated rather than hidden:</b> OpenAI's {@code image_url.detail}
     * (low/high/auto) is dropped. Spring AI's mapper builds {@code MediaContent.ImageUrl} with the
     * URL alone, so there is no seam to carry it through the Media path — closing it means going
     * around the model layer, as {@code ReasoningWireCapture} does. Accepted and not honoured, and
     * this comment is the honesty about it until it is fixed.
     */
    private static Message toUserMessage(ChatMessage msg) {
        List<Media> media = msg.contentParts().stream()
                .filter(ContentPart::isImage)
                .map(part -> part.imageUrl() == null ? null : part.imageUrl().url())
                .filter(url -> url != null && !url.isBlank())
                .map(OpenAiDtoMapper::imageMedia)
                .toList();
        if (media.isEmpty()) {
            return new UserMessage(msg.content());
        }
        return UserMessage.builder()
                .text(msg.content() == null ? "" : msg.content())
                .media(media)
                .build();
    }

    /** Wraps one image URL. The declared mime comes from a {@code data:} URI when it carries one,
     *  because that is free accuracy; otherwise {@code image/png} stands in as the branch selector
     *  described above. Neither value reaches the provider. */
    private static Media imageMedia(String url) {
        MimeType mimeType = MimeTypeUtils.IMAGE_PNG;
        if (url.startsWith("data:")) {
            int semi = url.indexOf(';');
            int comma = url.indexOf(',');
            int end = semi > 0 ? semi : comma;
            if (end > "data:".length()) {
                try {
                    mimeType = MimeTypeUtils.parseMimeType(url.substring("data:".length(), end));
                } catch (RuntimeException ignored) {
                    // A malformed data: URI is the caller's business, not a reason to fail the
                    // request here - the URL still crosses verbatim under the default selector.
                }
            }
        }
        return Media.builder().mimeType(mimeType).data(url).build();
    }

    static ChatCompletionResponse mapResponse(ChatResponse aiResponse, String model) {
        return mapResponse(aiResponse, model, null);
    }

    static ChatCompletionResponse mapResponse(ChatResponse aiResponse, String model, String reasoning) {
        return mapResponse(aiResponse, model, reasoning,
                QuirkSet.ReasoningTokens.INCLUDED_IN_COMPLETION);
    }

    /**
     * {@code reasoning} is the already-resolved pass-through value (the adapter combines the
     * reasoningField quirk, the client's opt-in, and the wire capture) — null means DROP, the
     * strict-compliance default. {@code reasoningTokens} is the usage dialect (the row's quirk):
     * see {@link #usageOf(org.springframework.ai.chat.metadata.Usage, QuirkSet.ReasoningTokens)}.
     */
    static ChatCompletionResponse mapResponse(ChatResponse aiResponse, String model, String reasoning,
                                              QuirkSet.ReasoningTokens reasoningTokens) {
        Generation generation = aiResponse.getResult();

        String content = Optional.ofNullable(generation)
                .map(Generation::getOutput)
                .map(AssistantMessage::getText)
                .orElse("");

        String finishReason = extractFinishReason(generation);

        // finish_reason passes through untouched: "tool_calls" is a value the client branches on
        // to decide whether to run something, so rewriting it would break the loop at its hinge.
        var choice = new ChatChoice(0,
                new ChatMessage("assistant", content, List.of(), reasoning,
                        toolCallsOf(generation, false), null, null),
                finishReason, logprobsOf(generation));

        Usage usage = null;
        if (aiResponse.getMetadata() != null && aiResponse.getMetadata().getUsage() != null) {
            usage = usageOf(aiResponse.getMetadata().getUsage(), reasoningTokens);
        }

        // The provider's own model claim, for the X-Provider-Model disclosure (@JsonIgnore
        // carrier - never the body: response.model stays the request-side value by ruling).
        String providerModel = aiResponse.getMetadata() != null
                && aiResponse.getMetadata().getModel() != null
                && !aiResponse.getMetadata().getModel().isBlank()
                ? aiResponse.getMetadata().getModel() : null;
        return new ChatCompletionResponse(
                generateId(), "chat.completion", Instant.now().getEpochSecond(),
                model, List.of(choice), usage).withProviderModel(providerModel);
    }


    /**
     * Token usage WITH the prompt-cache breakdown, which required reading
     * {@code getNativeUsage()} — Spring AI's {@code Usage} abstraction carries only
     * prompt/completion/total, and the gateway had never opened that escape hatch, so every
     * cached token was invisible to pricing.
     *
     * <p>OpenAI reports {@code cached_tokens} nested INSIDE {@code prompt_tokens}, so the total was
     * always correct here and only the PRICE was wrong: those tokens were billed at the full input
     * rate though the provider charged a fraction. The uncached remainder is therefore a
     * subtraction, and there is no write bucket — OpenAI bills cache population as ordinary input.
     */
    static Usage usageOf(org.springframework.ai.chat.metadata.Usage u) {
        return usageOf(u, QuirkSet.ReasoningTokens.INCLUDED_IN_COMPLETION);
    }

    /**
     * Reasoning-token dialects (the {@code reasoningTokens} quirk; the per-vendor census lives in
     * {@code ReasoningTokenAccountingTest} - this file may not name vendors). Some providers
     * EXCLUDE reasoning from {@code completion_tokens}, folding it only into {@code total_tokens};
     * the protocol's own dialect INCLUDES it. On EXCLUDED_FROM_COMPLETION the fold below
     * normalizes to the included dialect: {@code completion_tokens += reasoning}, where reasoning
     * is {@code completion_tokens_details.reasoning_tokens} when the provider reports it, else
     * the {@code total - prompt - completion} remainder (clamped at zero - a provider whose books
     * already balance has nothing to fold). After the fold, {@code prompt + completion == total}
     * holds in both dialects, and every consumer of completion tokens - ledger, budgets, the
     * bandit's cost signal, and a client doing its own arithmetic - counts the reasoning tokens
     * the provider bills for.
     *
     * <p>PRICING BAND: folding into completion prices reasoning at the OUTPUT rate, which is the
     * excluding vendor's own band for them - checked against that vendor's pricing docs rather
     * than assumed from the protocol's choice. A future vendor pricing reasoning at some third
     * band cannot use this flag and needs its own.
     */
    static Usage usageOf(org.springframework.ai.chat.metadata.Usage u,
                         QuirkSet.ReasoningTokens reasoningTokens) {
        if (u == null || u instanceof org.springframework.ai.chat.metadata.EmptyUsage) return null;
        int prompt     = u.getPromptTokens()     != null ? u.getPromptTokens()     : 0;
        int completion = u.getCompletionTokens() != null ? u.getCompletionTokens() : 0;

        if (reasoningTokens == QuirkSet.ReasoningTokens.EXCLUDED_FROM_COMPLETION) {
            Integer detail = null;
            if (u.getNativeUsage() instanceof OpenAiApi.Usage nativeUsage
                    && nativeUsage.completionTokenDetails() != null) {
                detail = nativeUsage.completionTokenDetails().reasoningTokens();
            }
            int reported = u.getTotalTokens() != null ? u.getTotalTokens() : prompt + completion;
            int reasoning = detail != null && detail > 0
                    ? detail
                    : Math.max(0, reported - prompt - completion);
            completion += reasoning;
        }

        int total      = u.getTotalTokens()      != null ? u.getTotalTokens()      : prompt + completion;

        Integer cacheRead = null;
        if (u.getNativeUsage() instanceof OpenAiApi.Usage nativeUsage
                && nativeUsage.promptTokensDetails() != null) {
            cacheRead = nativeUsage.promptTokensDetails().cachedTokens();
        }
        if (cacheRead == null || cacheRead <= 0) {
            return new Usage(prompt, completion, total);   // byte-identical to the pre-cache shape
        }
        // The invariant the DTO documents: uncached + read + write == prompt. Clamped at zero
        // because a provider reporting more cached than prompt tokens is nonsense we forward
        // rather than crash on.
        int uncached = Math.max(0, prompt - cacheRead);
        return new Usage(prompt, completion, total, uncached, cacheRead, null);
    }

    static ChatChunk mapChunk(ChatResponse aiChunk, String model, String id, long created) {
        return mapChunk(aiChunk, model, id, created, false);
    }

    static ChatChunk mapChunk(ChatResponse aiChunk, String model, String id, long created,
                              boolean includeReasoning) {
        return mapChunk(aiChunk, model, id, created, includeReasoning,
                QuirkSet.ReasoningTokens.INCLUDED_IN_COMPLETION);
    }

    /** Streaming twin of the reasoning policy - R1-style reasoning DELTAS attach only on opt-in.
     *  The final chunk's usage runs the same reasoning-token fold as the sync path (the
     *  {@code reasoningTokens} quirk): streamed responses ledger through this usage object. */
    static ChatChunk mapChunk(ChatResponse aiChunk, String model, String id, long created,
                              boolean includeReasoning, QuirkSet.ReasoningTokens reasoningTokens) {
        Generation result = aiChunk.getResult();

        String content = Optional.ofNullable(result)
                .map(Generation::getOutput)
                .map(AssistantMessage::getText)
                .orElse(null);

        String finishReason = extractFinishReason(result);
        String reasoning = includeReasoning ? QuirkTransforms.reasoningOf(result) : null;

        var delta  = new ChatMessage("assistant", content, List.of(), reasoning,
                toolCallsOf(result, true), null, null);
        var choice = new ChatChoiceDelta(0, delta, finishReason, logprobsOf(result));

        // Providers that report stream usage do it on ONE (final) chunk; attach it there so the
        // accumulator can ledger real tokens for streamed responses. A zero-total usage object
        // (Spring AI's empty default on ordinary deltas) stays off the wire.
        Usage usage = null;
        if (aiChunk.getMetadata() != null && aiChunk.getMetadata().getUsage() != null
                && aiChunk.getMetadata().getUsage().getTotalTokens() != null
                && aiChunk.getMetadata().getUsage().getTotalTokens() > 0) {
            usage = usageOf(aiChunk.getMetadata().getUsage(), reasoningTokens);
        }
        return new ChatChunk(id, "chat.completion.chunk", created, model, List.of(choice), usage);
    }

    /**
     * Spring AI's tool calls to ours. Returns {@code null} rather than an empty list when there are
     * none, because {@link ChatMessage} is {@code NON_NULL}: an empty list would put
     * {@code "tool_calls": []} on every ordinary assistant message and change what clients see.
     *
     * <h2>The index is SYNTHESIZED, and that is a known limitation</h2>
     * <p>OpenAI puts {@code index} on every streaming tool-call delta and it is the key a client
     * joins fragments by. It exists on the wire ({@code OpenAiApi.ToolCall.index}) but Spring AI
     * 1.1.0 DISCARDS it: {@code OpenAiChatModel.buildGeneration} builds
     * {@code new AssistantMessage.ToolCall(id, "function", name, arguments)}, a type with no index
     * component, and streaming shares that path via {@code chunkToChatCompletion}. So the value
     * below is derived from position within the chunk.
     *
     * <p>That derivation is correct for a single tool call, which is the overwhelmingly common
     * case, and correct for a complete multi-call sync response. It is NOT reliable for
     * INTERLEAVED PARALLEL calls while streaming: a continuation fragment for index 1 arrives
     * alone in its chunk and is emitted at position 0. Commit 5 owns the join and should read the
     * raw wire rather than trust this - {@link ReasoningWireCapture} is the existing precedent for
     * exactly this problem, reading a field off the raw JSON because Spring AI's model layer does
     * not surface it.
     */
    private static Object logprobsOf(Generation generation) {
        return generation == null || generation.getMetadata() == null ? null
                : generation.getMetadata().get("logprobs");
    }

    private static List<ToolCall> toolCallsOf(Generation generation, boolean streaming) {
        List<AssistantMessage.ToolCall> calls = Optional.ofNullable(generation)
                .map(Generation::getOutput)
                .map(AssistantMessage::getToolCalls)
                .orElse(List.of());
        if (calls.isEmpty()) {
            return null;
        }
        List<ToolCall> out = new ArrayList<>(calls.size());
        for (int i = 0; i < calls.size(); i++) {
            AssistantMessage.ToolCall call = calls.get(i);
            out.add(new ToolCall(
                    blankToNull(call.id()),          // absent on continuation deltas, as OpenAI has it
                    call.type() == null ? "function" : call.type(),
                    // arguments is NOT blank-normalised: "" is meaningful on a first delta.
                    new FunctionCall(blankToNull(call.name()), call.arguments()),
                    streaming ? i : null));          // sync carries no index - OpenAI's shape
        }
        return out;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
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
