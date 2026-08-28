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

    /** Reassemble as a CORRECT client does: skip chunks with no choices. The trailing usage chunk
     *  carries {@code choices: []} (OpenAI's shape), and this helper used to do an unconditional
     *  {@code choices().get(0)} - which is exactly the assumption a naive consumer makes and
     *  exactly why the usage chunk must be shaped the way OpenAI shapes it rather than by
     *  hanging usage off the finish chunk. */
    private static String reassemble(List<ChatChunk> chunks) {
        return chunks.stream()
                .filter(c -> !c.choices().isEmpty())
                .map(c -> c.choices().get(0).delta().content())
                .filter(Objects::nonNull)
                .reduce("", String::concat);
    }

    @Test
    void singleModeIsRoleThenOneContentChunkThenFinish() {
        var replayer = new StreamingCacheReplayer("single", 0, JSON);
        List<ChatChunk> chunks = replayer.toChunks(resp(ANSWER));

        // role + content + finish + the trailing usage chunk. The fourth is new: this fixture's
        // response has always carried Usage(10, 8, 18) and the replayer has always dropped it,
        // which is the defect StreamingUsageOnTheWireTest now pins ON THE WIRE.
        assertThat(chunks).hasSize(4);
        assertThat(chunks.get(3).usage()).isNotNull();
        assertThat(chunks.get(3).choices()).isEmpty();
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
