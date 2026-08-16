package dev.pointsman.gateway.streaming;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

class StreamingCacheReplayerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String ANSWER = "Paris is the capital of France.";

    private static ChatCompletionResponse resp(String content) {
        return new ChatCompletionResponse("chatcmpl-1", "chat.completion", 1_700_000_000L, "gpt-4o-mini",
                List.of(new ChatChoice(0, new ChatMessage("assistant", content), "stop")), new Usage(10, 8, 18));
    }

    private static String reassemble(List<ChatChunk> chunks) {
        return chunks.stream()
                .map(c -> c.choices().get(0).delta().content())
                .filter(Objects::nonNull)
                .reduce("", String::concat);
    }

    @Test
    void singleModeIsRoleThenOneContentChunkThenFinish() {
        var replayer = new StreamingCacheReplayer("single", 0, JSON);
        List<ChatChunk> chunks = replayer.toChunks(resp(ANSWER));

        assertThat(chunks).hasSize(3);
        assertThat(chunks).allSatisfy(c -> assertThat(c.object()).isEqualTo("chat.completion.chunk"));
        // role δ
        assertThat(chunks.get(0).choices().get(0).delta().role()).isEqualTo("assistant");
        assertThat(chunks.get(0).choices().get(0).delta().content()).isNull();
        // one content δ carrying the whole answer
        assertThat(chunks.get(1).choices().get(0).delta().content()).isEqualTo(ANSWER);
        // finish δ — empty delta, finish_reason=stop
        assertThat(chunks.get(2).choices().get(0).finishReason()).isEqualTo("stop");
        assertThat(chunks.get(2).choices().get(0).delta().content()).isNull();
    }

    @Test
    void pacedModeSplitsIntoManyContentChunksLosslessly() {
        var replayer = new StreamingCacheReplayer("paced", 0, JSON);
        List<ChatChunk> chunks = replayer.toChunks(resp(ANSWER));

        assertThat(chunks.size()).isGreaterThan(3);          // role + several words + finish
        assertThat(reassemble(chunks)).isEqualTo(ANSWER);    // pieces concatenate back to the exact answer
    }

    @Test
    void chunksSerialiseAsDeltaShapeNotMessageShape() throws Exception {
        var replayer = new StreamingCacheReplayer("single", 0, JSON);
        String contentChunk = JSON.writeValueAsString(replayer.toChunks(resp("hi there friend")).get(1));

        // This is the bug guard: a streaming client parses delta, not message.
        assertThat(contentChunk).contains("\"object\":\"chat.completion.chunk\"");
        assertThat(contentChunk).contains("\"delta\"").contains("\"content\":\"hi there friend\"");
        assertThat(contentChunk).doesNotContain("\"message\"");
    }
}
