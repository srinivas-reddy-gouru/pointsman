package io.illg.gateway.streaming;

import io.illg.gateway.api.dto.ChatChoiceDelta;
import io.illg.gateway.api.dto.ChatChunk;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.api.dto.ChatMessage;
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
}
