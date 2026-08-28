package dev.pointsman.gateway.streaming;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.testkit.SseCapture;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The token counts a streamed CLIENT receives - asserted on the serialized SSE, not on the
 * assembled response and not on the ledger row.
 *
 * <p><b>Why the seam matters more than the fix.</b> The replayer built role, content and finish
 * deltas through a helper calling the usage-less {@code ChatChunk} constructor, and never read
 * {@code cached.usage()}. Meanwhile the assembled response carried real usage, the ledger wrote
 * real tokens - 420 rows across five providers with none at zero - and every existing test
 * asserted on one of those two. Five providers were live-verified through the stream-usage arc
 * and this still shipped, because the loss happens after the last object anyone was checking.
 *
 * <p>Two paths reach this replayer and both were affected: streamed CACHE HITS, since it was
 * written, and since an enforcing output guardrail was enabled, EVERY streamed request - an
 * output rule cannot run on a live stream, so the gateway completes normally and replays.
 */
class StreamingUsageOnTheWireTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static ChatCompletionResponse withUsage(Usage usage) {
        return new ChatCompletionResponse("chatcmpl-1", "chat.completion", 1_700_000_000L,
                "deepseek-chat",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "Paris."), "stop")), usage);
    }

    private static List<JsonNode> chunksOn(String replayMode, ChatCompletionResponse response)
            throws Exception {
        String sse = SseCapture.textOf(
                new StreamingCacheReplayer(replayMode, 0, JSON).replay(response));
        List<JsonNode> out = new java.util.ArrayList<>();
        for (String data : SseCapture.dataLines(sse)) {
            if (!"[DONE]".equals(data)) {
                out.add(JSON.readTree(data));
            }
        }
        return out;
    }

    /**
     * M-STREAMED-CLIENT-RECEIVES-USAGE. The non-negotiable one. A replayed response whose usage is
     * present server-side must put those counts on the wire, or a streamed caller is billed for
     * tokens it is never told about.
     */
    @Test
    void M_STREAMED_CLIENT_RECEIVES_USAGE() throws Exception {
        List<JsonNode> chunks = chunksOn("single", withUsage(new Usage(10, 8, 18)));

        JsonNode usageChunk = chunks.stream()
                .filter(c -> c.hasNonNull("usage"))
                .reduce((a, b) -> b)
                .orElseThrow(() -> new AssertionError(
                        "no chunk on the wire carried usage; the client cannot see its token counts"));

        assertThat(usageChunk.get("usage").get("prompt_tokens").asInt()).isEqualTo(10);
        assertThat(usageChunk.get("usage").get("completion_tokens").asInt()).isEqualTo(8);
        assertThat(usageChunk.get("usage").get("total_tokens").asInt()).isEqualTo(18);
    }

    /**
     * M-USAGE-CHUNK-MATCHES-OPENAI-SHAPE. OpenAI puts usage on a FINAL chunk of its own, after the
     * finish chunk, with an empty choices array - so a client reading choices[0] on every chunk
     * does not trip over it. Shape, order and emptiness are all part of the contract.
     */
    @Test
    void M_USAGE_CHUNK_MATCHES_OPENAI_SHAPE() throws Exception {
        List<JsonNode> chunks = chunksOn("single", withUsage(new Usage(10, 8, 18)));

        JsonNode last = chunks.get(chunks.size() - 1);
        assertThat(last.hasNonNull("usage")).as("usage rides the LAST chunk").isTrue();
        assertThat(last.get("choices")).as("choices is present and EMPTY, as OpenAI sends it")
                .isNotNull();
        assertThat(last.get("choices").isArray()).isTrue();
        assertThat(last.get("choices")).isEmpty();
        assertThat(last.get("object").asText()).isEqualTo("chat.completion.chunk");

        // ...and it comes AFTER the finish chunk, which keeps its own shape.
        JsonNode finish = chunks.get(chunks.size() - 2);
        assertThat(finish.get("choices").get(0).get("finish_reason").asText()).isEqualTo("stop");
        assertThat(finish.hasNonNull("usage")).isFalse();
    }

    /**
     * M-NO-USAGE-NO-CHUNK. A response the provider reported no usage for must not gain an invented
     * one. The wire shape stays exactly what it was, so nothing downstream starts seeing zeroes
     * where it used to see absence - the same present-only discipline the reward composition uses.
     */
    @Test
    void M_NO_USAGE_NO_CHUNK() throws Exception {
        List<JsonNode> chunks = chunksOn("single", withUsage(null));

        assertThat(chunks).isNotEmpty();
        assertThat(chunks).noneSatisfy(c -> assertThat(c.hasNonNull("usage")).isTrue());
        assertThat(chunks.get(chunks.size() - 1).get("choices").get(0).get("finish_reason").asText())
                .isEqualTo("stop");
    }

    /**
     * M-PACED-MODE-ALSO-CARRIES-USAGE. The two replay modes differ only in how content is split;
     * a mode-specific fix would be a fix for half the deployments.
     */
    @Test
    void M_PACED_MODE_ALSO_CARRIES_USAGE() throws Exception {
        List<JsonNode> chunks = chunksOn("paced", withUsage(new Usage(3, 4, 7)));

        assertThat(chunks.get(chunks.size() - 1).get("usage").get("total_tokens").asInt())
                .isEqualTo(7);
    }

    /**
     * M-CONTENT-SURVIVES-THE-NEW-CHUNK. The content the client reassembles is unchanged by adding
     * a trailing usage chunk - it carries no delta and must not disturb the text.
     */
    @Test
    void M_CONTENT_SURVIVES_THE_NEW_CHUNK() throws Exception {
        List<JsonNode> chunks = chunksOn("paced", withUsage(new Usage(3, 4, 7)));

        StringBuilder assembled = new StringBuilder();
        for (JsonNode c : chunks) {
            for (JsonNode choice : c.get("choices")) {
                JsonNode content = choice.path("delta").get("content");
                if (content != null && !content.isNull()) {
                    assembled.append(content.asText());
                }
            }
        }
        assertThat(assembled.toString()).isEqualTo("Paris.");
    }

    /**
     * M-THE-STREAM-STILL-ENDS-WITH-DONE. The usage chunk goes before the terminator, never after -
     * a client that stops reading at [DONE] (every OpenAI SDK does) would otherwise never see it,
     * which would be this same defect wearing a fix.
     */
    @Test
    void M_THE_STREAM_STILL_ENDS_WITH_DONE() throws Exception {
        String sse = SseCapture.textOf(new StreamingCacheReplayer("single", 0, JSON)
                .replay(withUsage(new Usage(10, 8, 18))));
        List<String> data = SseCapture.dataLines(sse);

        assertThat(data.get(data.size() - 1)).isEqualTo("[DONE]");
        assertThat(data.get(data.size() - 2)).contains("\"usage\"");
    }
}
