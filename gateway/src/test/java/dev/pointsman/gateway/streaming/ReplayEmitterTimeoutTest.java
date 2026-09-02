package dev.pointsman.gateway.streaming;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The cache replayer's emitter carried its own five-minute literal; the documented setting
 * {@code pointsman.streaming.sse-timeout-ms} reached the live stream's emitter and not this one
 * until 2026-09-02. Now both read the same value, and the shipped default is written once.
 */
class ReplayEmitterTimeoutTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static ChatCompletionResponse resp() {
        return new ChatCompletionResponse("chatcmpl-1", "chat.completion", 1_700_000_000L, "gpt-4o-mini",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "Paris."), "stop")), new Usage(10, 8, 18));
    }

    @Test
    @DisplayName("the replay emitter carries the configured SSE timeout")
    void configuredTimeoutReachesTheEmitter() {
        var replayer = new StreamingCacheReplayer("single", 0, JSON, 1_234L);
        assertThat(replayer.replay(resp()).getTimeout()).isEqualTo(1_234L);
    }

    @Test
    @DisplayName("without configuration it is the one shipped default, five minutes")
    void shippedDefaultIsFiveMinutes() {
        var replayer = new StreamingCacheReplayer("single", 0, JSON);
        assertThat(replayer.replay(resp()).getTimeout()).isEqualTo(StreamingDefaults.SSE_TIMEOUT_MS);
        assertThat(StreamingDefaults.SSE_TIMEOUT_MS).isEqualTo(300_000L);
    }
}
