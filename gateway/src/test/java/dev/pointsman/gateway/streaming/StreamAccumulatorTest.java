package dev.pointsman.gateway.streaming;

import dev.pointsman.gateway.api.dto.ChatChoiceDelta;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class StreamAccumulatorTest {

    private static ChatChunk chunk(ChatMessage delta, String finish) {
        return new ChatChunk("id1", "chat.completion.chunk", 1_700_000_000L, "gpt-4o-mini",
                List.of(new ChatChoiceDelta(0, delta, finish)));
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
}
