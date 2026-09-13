package dev.pointsman.gateway.streaming;

import dev.pointsman.gateway.api.dto.ChatChoiceDelta;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.FunctionCall;
import dev.pointsman.gateway.api.dto.ToolCall;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class StreamAccumulatorTest {
    @org.junit.jupiter.api.Test
    void assemblyStopsAtItsBoundInsteadOfGrowingUntilOom() {
        var accumulator = new StreamAccumulator(3);
        var chunk = new dev.pointsman.gateway.api.dto.ChatChunk("id", "chat.completion.chunk", 0, "m",
                java.util.List.of(new dev.pointsman.gateway.api.dto.ChatChoiceDelta(0,
                        new dev.pointsman.gateway.api.dto.ChatMessage("assistant", "four"), null)), null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> accumulator.add(chunk))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("assembly limit");
        org.assertj.core.api.Assertions.assertThat(accumulator.hasContent()).isFalse();
    }


    private static ChatChunk chunk(ChatMessage delta, String finish) {
        return new ChatChunk("id1", "chat.completion.chunk", 1_700_000_000L, "gpt-4o-mini",
                List.of(new ChatChoiceDelta(0, delta, finish)));
    }

    @Test void configuredToolCallLimitRejectsNewIndicesButAllowsContinuation() {
        var acc = new StreamAccumulator(1000, 1);
        var first = new ToolCall("a", "function", new FunctionCall("f", "{"), 0);
        var rest = new ToolCall(null, null, new FunctionCall(null, "}"), 0);
        acc.add(chunk(new ChatMessage("assistant", null, List.of(), null, List.of(first), null, null), null));
        acc.add(chunk(new ChatMessage(null, null, List.of(), null, List.of(rest), null, null), null));
        assertThat(acc.toResponse().choices().getFirst().message().toolCalls().getFirst().function().arguments()).isEqualTo("{}");
        var second = new ToolCall("b", "function", new FunctionCall("g", "{}"), 1);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> acc.add(chunk(
                new ChatMessage(null, null, List.of(), null, List.of(second), null, null), null)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("1 tool calls");
    }

    @Test
    void assemblesContentRoleAndFinishFromDeltas() {
        var acc = new StreamAccumulator();
        acc.add(chunk(new ChatMessage("assistant", null), null));
        acc.add(chunk(new ChatMessage(null, "Hello"), null));
        acc.add(chunk(new ChatMessage(null, " world"), null));
        acc.add(chunk(new ChatMessage(null, null), "stop"));

        assertThat(acc.hasContent()).isTrue();
        ChatCompletionResponse r = acc.toResponse();
        assertThat(r.object()).isEqualTo("chat.completion");           // assembled non-streaming shape
        assertThat(r.id()).isEqualTo("id1");
        assertThat(r.model()).isEqualTo("gpt-4o-mini");
        assertThat(r.choices().get(0).message().role()).isEqualTo("assistant");
        assertThat(r.choices().get(0).message().content()).isEqualTo("Hello world");
        assertThat(r.choices().get(0).finishReason()).isEqualTo("stop");
    }

    @Test
    void aStreamWithNoContentIsNotCacheable() {
        var acc = new StreamAccumulator();
        acc.add(chunk(new ChatMessage("assistant", null), null)); // role only, no content
        assertThat(acc.hasContent()).isFalse();
    }

    /**
     * B-3 (streaming abort under-charges when usage rides the terminal chunk) — many providers send
     * {@code usage} only in the FINAL SSE chunk. When a client disconnects before that chunk there is no
     * provider usage, so the budget reconcile must fall back to a LOCAL token tally instead of charging
     * zero (which would hand the tenant the whole partial stream free). This is that tally.
     *
     * <p>Flip-to-red (money-code evidence standard): make {@code estimatedCompletionTokens} return 0 and
     * this reddens — the abort path would then charge nothing and the partial stream is free.
     */
    @Test
    void partialStreamWithoutProviderUsageStillTalliesNonZeroTokens() {
        var acc = new StreamAccumulator();
        acc.add(chunk(new ChatMessage("assistant", null), null));                 // role, no usage
        acc.add(chunk(new ChatMessage(null, "A partial answer the client aborted before the "
                + "usage-bearing terminal chunk arrived."), null));               // content, still no usage
        // No terminal usage chunk (the abort) → toResponse().usage() is null; the tally must NOT be zero.
        assertThat(acc.toResponse().usage()).as("no provider usage on abort").isNull();
        assertThat(acc.estimatedCompletionTokens())
                .as("B-3: the partial stream is charged a local tally, never free").isGreaterThan(0L);
    }

    // ── T-6: tool calls and incomplete streams (commit 5) ─────────────────────

    private static ChatChunk toolChunk(String finish) {
        ChatMessage delta = new ChatMessage("assistant", null, List.of(), null,
                List.of(new ToolCall("call_1", "function",
                        new FunctionCall("get_weather", "{\"city\":\"Berlin\"}"), 0)),
                null, null);
        return new ChatChunk("id1", "chat.completion.chunk", 1_700_000_000L, "gpt-4o-mini",
                List.of(new ChatChoiceDelta(0, delta, finish)));
    }

    @Test
    void aToolCallStreamIsWorthKeepingEvenThoughItHasNoContent() {
        var acc = new StreamAccumulator();
        acc.add(toolChunk("tool_calls"));

        // A tool-call answer has NULL content by design - the whole answer is the call. Gating on
        // content alone made such a stream invisible: nothing assembled, so actualTokens(null)
        // ledgered ZERO for a response the provider charged for. That is the same defect
        // ExactlyOnceAccountingTest was written for, returning through a door content-only
        // reasoning left open.
        assertThat(acc.hasContent())
                .as("a stream whose entire answer is a tool call must still be assembled")
                .isTrue();
        assertThat(acc.toResponse().choices().get(0).message().toolCalls())
                .as("and the assembled response must CARRY the call, or a cache replay serves an "
                        + "assistant turn that asks for nothing")
                .isNotNull()
                .singleElement()
                .satisfies(c -> assertThat(c.function().name()).isEqualTo("get_weather"));
    }

    @Test
    void aStreamThatEndsBeforeFinishReasonIsNotComplete() {
        var acc = new StreamAccumulator();
        acc.add(chunk(new ChatMessage("assistant", "partial ans"), null));

        assertThat(acc.isComplete())
                .as("no finish_reason arrived - the connection dropped mid-answer. Caching this "
                        + "would serve the truncation to every later identical request")
                .isFalse();
        assertThat(acc.hasContent())
                .as("it still has content, which is why hasContent() alone was never the right "
                        + "cache gate - the two questions are different")
                .isTrue();
    }

    @Test
    void aStreamThatReachedFinishReasonIsComplete() {
        var acc = new StreamAccumulator();
        acc.add(chunk(new ChatMessage("assistant", "done"), null));
        acc.add(chunk(new ChatMessage(null, null), "stop"));

        assertThat(acc.isComplete()).isTrue();
    }

    @Test
    void toolCallFragmentsConcatenateIfAProviderEverSendsThem() {
        // Spring AI merges upstream today (pinned in ToolCallRoundTripTest), so the mapper emits
        // one assembled call. This asserts the accumulator would not CORRUPT fragments if that
        // ever changed - it appends by index rather than overwriting.
        var acc = new StreamAccumulator();
        acc.add(toolChunkPart("call_1", "get_weather", "{\"city\":", null));
        acc.add(toolChunkPart(null, null, "\"Berlin\"}", "tool_calls"));

        var calls = acc.toResponse().choices().get(0).message().toolCalls();
        assertThat(calls).singleElement().satisfies(c -> {
            assertThat(c.id()).isEqualTo("call_1");
            assertThat(c.function().name()).isEqualTo("get_weather");
            assertThat(c.function().arguments()).isEqualTo("{\"city\":\"Berlin\"}");
        });
    }

    private static ChatChunk toolChunkPart(String id, String name, String args, String finish) {
        ChatMessage delta = new ChatMessage("assistant", null, List.of(), null,
                List.of(new ToolCall(id, "function", new FunctionCall(name, args), 0)),
                null, null);
        return new ChatChunk("id1", "chat.completion.chunk", 1_700_000_000L, "gpt-4o-mini",
                List.of(new ChatChoiceDelta(0, delta, finish)));
    }
}
