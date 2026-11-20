package dev.pointsman.gateway.streaming;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatChoiceDelta;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;

import dev.pointsman.gateway.api.dto.FunctionCall;
import dev.pointsman.gateway.api.dto.ToolCall;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Accumulates streaming {@link ChatChunk} deltas (the write path of streaming-response caching) into a
 * single assembled {@link ChatCompletionResponse}, so the answer can be cached once and later replayed
 * in either transport. Fed each chunk as it is forwarded to the client; the result is stored only when
 * the stream completes successfully (never a partial / errored / cancelled stream).
 */
public class StreamAccumulator {

    public static final int DEFAULT_MAX_CHARS = 524288;
    public static final int DEFAULT_MAX_TOOL_CALLS = 128;
    private final int maxChars;
    private final int maxToolCalls;
    private long retainedChars;

    public StreamAccumulator() { this(DEFAULT_MAX_CHARS); }
    public StreamAccumulator(int maxChars) { this(maxChars, DEFAULT_MAX_TOOL_CALLS); }
    public StreamAccumulator(int maxChars, int maxToolCalls) {
        if (maxToolCalls < 1) throw new IllegalArgumentException("stream tool-call limit must be positive");
        this.maxToolCalls = maxToolCalls;
        if (maxChars < 1) throw new IllegalArgumentException("stream assembly limit must be positive");
        this.maxChars = maxChars;
    }

    private void reserve(String value) {
        if (value == null) return;
        retainedChars += value.length();
        if (retainedChars > maxChars)
            throw new IllegalStateException("Provider response exceeds the stream assembly limit");
    }

    private final StringBuilder content = new StringBuilder();
    private String id;
    private String model;
    private long created;
    private String role = "assistant";
    private String finishReason;
    private dev.pointsman.gateway.api.dto.Usage usage;
    /** Tool calls under assembly, keyed by their delta index so fragments land on the right call. */
    private final Map<Integer, PartialToolCall> toolCalls = new LinkedHashMap<>();

    /** One tool call being assembled across deltas; arguments append, everything else latches. */
    private static final class PartialToolCall {
        private String id;
        private String type;
        private String name;
        private final StringBuilder arguments = new StringBuilder();
    }

    /** Fold one streamed chunk into the running answer. */
    public void add(ChatChunk chunk) {
        if (chunk.choices() != null) {
            for (var choice : chunk.choices()) {
                var message = choice.delta();
                if (message == null) continue;
                reserve(message.content());
                reserve(message.reasoningContent());
                if (message.toolCalls() != null) {
                    for (var call : message.toolCalls()) {
                        reserve(call.id()); reserve(call.type());
                        if (call.function() != null) {
                            reserve(call.function().name()); reserve(call.function().arguments());
                        }
                    }
                }
            }
        }
        if (id == null) {
            id = chunk.id();
            model = chunk.model();
            created = chunk.created();
        }
        if (chunk.usage() != null) {
            usage = chunk.usage();   // the provider's usage-bearing (final) chunk — keep the last
        }
        if (chunk.choices() == null) {
            return;
        }
        for (ChatChoiceDelta d : chunk.choices()) {
            if (d.delta() != null) {
                if (d.delta().role() != null) {
                    role = d.delta().role();
                }
                if (d.delta().content() != null) {
                    content.append(d.delta().content());
                }
                foldToolCalls(d.delta().toolCalls());
            }
            if (d.finishReason() != null) {
                finishReason = d.finishReason();
            }
        }
    }

    /**
     * Fold one delta's tool calls into the running set. Keyed by INDEX rather than list position,
     * so an interleaved continuation lands on its own call: appending by position would splice two
     * parallel calls' arguments into each other. Spring AI merges upstream today, so in practice
     * one complete call arrives - this stays correct if that ever stops being true.
     */
    private void foldToolCalls(List<ToolCall> deltas) {
        if (deltas == null) {
            return;
        }
        for (int i = 0; i < deltas.size(); i++) {
            ToolCall delta = deltas.get(i);
            int index = delta.index() != null ? delta.index() : i;
            if (!toolCalls.containsKey(index) && toolCalls.size() >= maxToolCalls) {
                throw new IllegalStateException("stream exceeds " + maxToolCalls + " tool calls");
            }
            PartialToolCall call = toolCalls.computeIfAbsent(index, k -> new PartialToolCall());
            if (delta.id() != null) {
                call.id = delta.id();
            }
            if (delta.type() != null) {
                call.type = delta.type();
            }
            if (delta.function() != null) {
                if (delta.function().name() != null) {
                    call.name = delta.function().name();
                }
                if (delta.function().arguments() != null) {
                    call.arguments.append(delta.function().arguments());
                }
            }
        }
    }

    /**
     * Whether the provider actually finished. A stream can reach Reactor's {@code onComplete}
     * without ever carrying a {@code finish_reason} - the upstream body simply ended - and that is
     * a TRUNCATED answer wearing a clean signal. Caching it would serve the truncation to every
     * later identical request, which is why this is a separate question from
     * {@link #hasContent()}: one asks "is there anything here", the other "did it end".
     */
    public boolean isComplete() {
        return finishReason != null;
    }

    /**
     * Whether the provider reported usage on this stream - the LEDGER's assembly gate. The split
     * (the T-6 precedent, extended): assembly-for-the-cache requires content, because serving an
     * empty answer to later identical requests is the truncation hazard; assembly-for-the-ledger
     * requires only that the provider reported what it billed. A reasoning model that spends its
     * whole max_tokens budget thinking produces a content-free stream WITH real usage - gating
     * the row on content made every such response free (and reward-less: the request vanished
     * from the bandit's view). Measured live on a 40-token cap: 15/40/55 billed, nothing visible.
     */
    public boolean hasUsage() {
        return usage != null;
    }

    /** Whether anything worth caching was accumulated (mirrors "only cache non-empty completions"). */
    public boolean hasContent() {
        // TOOL CALLS COUNT. A tool-call answer has null content by design - the call IS the answer -
        // so gating on text alone made such a stream invisible: nothing was assembled, and
        // actualTokens(null) then ledgered ZERO for a response the provider charged for, with the
        // provider's own usage sitting captured and unreachable one field away. That is the defect
        // ExactlyOnceAccountingTest exists for, returning through a door content-only reasoning
        // left open.
        return content.length() > 0 || !toolCalls.isEmpty();
    }

    /**
     * B-3: a local completion-token tally for when the provider reported NO stream usage (an abort
     * before a usage-bearing chunk, or an adapter that doesn't map stream usage). The same
     * chars/token heuristic {@code TokenEstimator}/{@code RequestProfile} use (one divisor,
     * {@code pointsman.estimate.chars-per-token}), over the visible content AND the tool-call
     * arguments that streamed (a tool-call answer is output the provider generated and billed).
     * Only consulted when {@code usage == null}.
     *
     * <p>Until the September 2026 review (F01) this fed the budget gate alone, while the ledger
     * and the rate counters settled such a stream at ZERO; the "never free" this javadoc promised
     * was true of one consumer in three. The controller now builds one ESTIMATED settlement value
     * from this number and the prompt estimate, and every consumer reads it.
     */
    public long estimatedCompletionTokens() {
        long chars = content.length();
        for (PartialToolCall call : toolCalls.values()) {
            chars += call.arguments.length();
        }
        return chars / (long) dev.pointsman.gateway.routing.RequestProfile.charsPerToken();
    }

    /**
     * The assembled non-streaming response for the cache AND the ledger. {@code usage} is the
     * provider's stream-reported counts when a usage-bearing chunk arrived (all four adapters map
     * the final chunk's usage now - the OpenAI shapes since the tools arc, Anthropic/Ollama since
     * the stream-usage fix, pinned by {@code ProviderStreamUsageTest}); {@code null} only when the
     * provider genuinely reported none (usage not requested, or an abort before the final chunk),
     * in which case the estimate fallback above becomes the ESTIMATED settlement value for the
     * budget, the counters and the ledger alike (F01).
     */
    /** The assembled calls in the SYNC shape: index dropped, because a complete tool_calls array
     *  does not carry one. Null rather than empty so NON_NULL keeps the key off ordinary answers. */
    private List<ToolCall> assembledToolCalls() {
        if (toolCalls.isEmpty()) {
            return null;
        }
        List<ToolCall> out = new ArrayList<>(toolCalls.size());
        for (PartialToolCall call : toolCalls.values()) {
            out.add(new ToolCall(call.id, call.type == null ? "function" : call.type,
                    new FunctionCall(call.name, call.arguments.toString())));
        }
        return out;
    }

    public ChatCompletionResponse toResponse() {
        return new ChatCompletionResponse(
                id, "chat.completion", created, model,
                List.of(new ChatChoice(0,
                        new ChatMessage(role, content.toString(), List.of(), null,
                                assembledToolCalls(), null, null),
                        finishReason)),
                usage);
    }
}
