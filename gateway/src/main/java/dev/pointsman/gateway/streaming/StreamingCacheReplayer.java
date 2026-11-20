package dev.pointsman.gateway.streaming;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatChoiceDelta;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Replays a cached {@link ChatCompletionResponse} as a Server-Sent Event stream — the read path of
 * streaming-response caching, on a {@code stream:true} hit.
 *
 * <h2>The mandatory bit</h2>
 * <p>The stored answer is a {@code chat.completion} object ({@code choices[].message}). Streaming
 * clients parse {@code choices[].delta}, so it <strong>must</strong> be re-shaped into
 * {@code chat.completion.chunk} events terminated with {@code data: [DONE]} — dumping the raw JSON is
 * the well-known bug that makes clients render garbage.
 *
 * <h2>Configurable chunking ({@code pointsman.cache.streaming.replay})</h2>
 * <ul>
 *   <li><strong>single</strong> (default) — the whole answer in one content delta; instant. The cache's
 *       speed is the point, so this is the right default.</li>
 *   <li><strong>paced</strong> — re-emit word-by-word with a small inter-chunk delay so a cached reply
 *       <em>looks</em> like live generation. Purely cosmetic UX (it deliberately slows an already-ready
 *       answer); enable only when the client needs the typewriter effect to match live calls.</li>
 * </ul>
 * Both modes produce identical {@code delta}-shaped chunks; only the number of content events and the
 * delay differ. Sending runs on a virtual thread so the request thread is freed immediately.
 */
@Component
public class StreamingCacheReplayer {

    private static final Logger log = LoggerFactory.getLogger(StreamingCacheReplayer.class);
    /** Replay emitters carry the same SSE timeout as live streams: {@code pointsman.streaming.sse-timeout-ms}.
     *  Until 2026-09-02 this was its own five-minute literal that the setting could not reach. */
    private final long sseTimeoutMs;
    /** Leading ws + word + trailing ws — concatenation reproduces the original content exactly. */
    private static final Pattern WORD = Pattern.compile("\\s*\\S+\\s*");

    public enum Mode { SINGLE, PACED }

    private final Mode mode;
    private final long paceDelayMs;
    private final ObjectMapper json;

    public StreamingCacheReplayer(String replay, long paceDelayMs, ObjectMapper json) {
        this(replay, paceDelayMs, json, StreamingDefaults.SSE_TIMEOUT_MS);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public StreamingCacheReplayer(@Value("${pointsman.cache.streaming.replay:single}") String replay,
                                  @Value("${pointsman.cache.streaming.pace-delay-ms:8}") long paceDelayMs,
                                  ObjectMapper json,
                                  @Value("${pointsman.streaming.sse-timeout-ms:" + StreamingDefaults.SSE_TIMEOUT_MS + "}")
                                  long sseTimeoutMs) {
        this.mode = "paced".equalsIgnoreCase(replay) ? Mode.PACED : Mode.SINGLE;
        this.paceDelayMs = paceDelayMs;
        this.json = json;
        this.sseTimeoutMs = sseTimeoutMs;
        log.info("StreamingCacheReplayer replay-mode={} pace-delay-ms={}", mode, paceDelayMs);
    }

    /** An {@link SseEmitter} that replays {@code cached} as {@code chat.completion.chunk} events + [DONE]. */
    public SseEmitter replay(ChatCompletionResponse cached) {
        SseEmitter emitter = new SseEmitter(sseTimeoutMs);
        List<ChatChunk> chunks = toChunks(cached);
        Map<String, String> mdc = MDC.getCopyOfContextMap(); // restored on the replay thread for correlated logs

        Thread.ofVirtual().name("cache-sse-replay").start(() -> {
            if (mdc != null) {
                MDC.setContextMap(mdc);
            }
            try {
                for (ChatChunk c : chunks) {
                    emitter.send(SseEmitter.event().data(json.writeValueAsString(c)));
                    if (mode == Mode.PACED && paceDelayMs > 0) {
                        Thread.sleep(paceDelayMs);
                    }
                }
                emitter.send(SseEmitter.event().data("[DONE]"));
                emitter.complete();
            } catch (Exception e) {
                log.debug("cached SSE replay aborted (client likely disconnected): {}", e.toString());
                emitter.completeWithError(e);
            } finally {
                MDC.clear();
            }
        });
        return emitter;
    }

    /** Re-shape the stored response into the chunk sequence: role δ → content δ(s) → finish δ. */
    List<ChatChunk> toChunks(ChatCompletionResponse cached) {
        List<ChatChunk> out = new ArrayList<>();
        if (cached.choices() == null || cached.choices().isEmpty()) {
            return out;
        }
        ChatChoice choice = cached.choices().get(0);
        ChatMessage message = choice.message();
        String role = (message != null && message.role() != null) ? message.role() : "assistant";
        String content = (message != null && message.content() != null) ? message.content() : "";
        String finish = choice.finishReason() != null ? choice.finishReason() : "stop";

        out.add(chunk(cached, new ChatChoiceDelta(0, new ChatMessage(role, null), null))); // role δ
        if (choice.logprobs() != null) {
            out.add(chunk(cached, new ChatChoiceDelta(0, new ChatMessage(null, content), null, choice.logprobs())));
        } else {
            for (String piece : split(content)) {
                out.add(chunk(cached, new ChatChoiceDelta(0, new ChatMessage(null, piece), null)));
            }
        }
        out.add(chunk(cached, new ChatChoiceDelta(0, new ChatMessage(null, null), finish))); // finish δ ({}, stop)

        // THE USAGE CHUNK. Everything above re-shapes a COMPLETE response into deltas, and until
        // this line it dropped the one field that has no delta form: the token counts. The
        // assembled response carried them, the ledger row carried them, and the bytes leaving the
        // process did not - so a streamed caller was billed for tokens it was never told about.
        //
        // OpenAI's shape, deliberately: a chunk of its OWN, after the finish chunk, with an EMPTY
        // choices array. A client reading choices[0] on every chunk must not trip over it, and one
        // that stops at [DONE] must still see it - so it goes before the terminator, never after.
        //
        // Absent usage adds NO chunk. A response the provider reported nothing for must not gain
        // an invented zero: the same present-only discipline the reward composition uses, for the
        // same reason - a fabricated number is worse than an honest absence.
        if (cached.usage() != null) {
            out.add(new ChatChunk(cached.id(), "chat.completion.chunk", cached.created(),
                    cached.model(), List.of(), cached.usage()));
        }
        return out;
    }

    private List<String> split(String content) {
        if (mode == Mode.SINGLE || content.isEmpty()) {
            return List.of(content);
        }
        List<String> pieces = new ArrayList<>();
        Matcher m = WORD.matcher(content);
        while (m.find()) {
            pieces.add(m.group());
        }
        return pieces.isEmpty() ? List.of(content) : pieces;
    }

    private static ChatChunk chunk(ChatCompletionResponse r, ChatChoiceDelta delta) {
        return new ChatChunk(r.id(), "chat.completion.chunk", r.created(), r.model(), List.of(delta));
    }
}
