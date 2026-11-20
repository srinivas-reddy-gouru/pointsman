package dev.pointsman.gateway.streaming;

import dev.pointsman.gateway.api.dto.ChatChoiceDelta;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.FunctionCall;
import dev.pointsman.gateway.api.dto.ToolCall;
import dev.pointsman.gateway.routing.RequestProfile;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The completion estimate a stream WITHOUT provider usage is settled at (Review 62 F2): visible content characters plus
 * streamed tool-call argument characters, divided by the chars-per-token divisor with INTEGER division. The docs said
 * "prompt-only"; that was one fixture's one-token reply rounding to zero, not the rule. These pin the arithmetic the docs
 * now state; the campaign-63 fake-provider fixture pins the same numbers through the ledger and the budget counter.
 */
class StreamEstimateArithmeticTest {

    private static ChatChunk content(String text) {
        return new ChatChunk("id", "chat.completion.chunk", 1_700_000_000L, "m",
                List.of(new ChatChoiceDelta(0, new ChatMessage("assistant", text), null)));
    }

    private static ChatChunk args(String arguments, boolean first) {
        ToolCall call = first ? new ToolCall("call_1", "function", new FunctionCall("lookup", arguments), 0)
                : new ToolCall(null, null, new FunctionCall(null, arguments), 0);
        return new ChatChunk("id", "chat.completion.chunk", 1_700_000_000L, "m",
                List.of(new ChatChoiceDelta(0, new ChatMessage("assistant", null, List.of(), null, List.of(call), null, null), null)));
    }

    @Test
    @DisplayName("a very short reply estimates ZERO output tokens: integer division, not rounding up")
    void tinyReplyRoundsToZero() {
        var acc = new StreamAccumulator();
        acc.add(content("ok"));
        assertThat(RequestProfile.charsPerToken()).isEqualTo(4);
        assertThat(acc.estimatedCompletionTokens()).isZero();
    }

    @Test
    @DisplayName("a longer reply: 403 characters over chunks estimate 100")
    void longerReplyIsFloorOfCharsOverDivisor() {
        var acc = new StreamAccumulator();
        String text = "x".repeat(403);
        for (int i = 0; i < text.length(); i += 50) {
            acc.add(content(text.substring(i, Math.min(text.length(), i + 50))));
        }
        assertThat(acc.estimatedCompletionTokens()).isEqualTo(100);
    }

    @Test
    @DisplayName("tool-call argument characters count, across fragments: 239 characters estimate 59")
    void toolArgumentsCount() {
        String a = "{\"q\": \"" + "y".repeat(230) + "\"}";
        var acc = new StreamAccumulator();
        acc.add(args(a.substring(0, a.length() / 2), true));
        acc.add(args(a.substring(a.length() / 2), false));
        assertThat(a).hasSize(239);
        assertThat(acc.estimatedCompletionTokens()).isEqualTo(59);
    }

    @Test
    @DisplayName("content and tool arguments are summed BEFORE the division")
    void contentAndArgumentsSumBeforeDividing() {
        var acc = new StreamAccumulator();
        acc.add(content("abc"));          // 3 characters alone would estimate 0
        acc.add(args("{}", true));        // 2 characters alone would estimate 0
        assertThat(acc.estimatedCompletionTokens()).isEqualTo(1);   // (3 + 2) / 4
    }
}
