package io.illg.gateway.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.proxy.OpenAiProvider;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;

import java.io.IOException;

/**
 * OpenAI-compatible chat completions endpoint.
 *
 * <ul>
 *   <li>Non-streaming ({@code "stream": false or absent}): returns a JSON object
 *       with {@code Content-Type: application/json}.</li>
 *   <li>Streaming ({@code "stream": true}): returns an SSE stream
 *       with {@code Content-Type: text/event-stream}. Each {@code data:} line is a
 *       JSON-serialised {@link io.illg.gateway.api.dto.ChatChunk}; the final line
 *       is {@code data: [DONE]}.</li>
 * </ul>
 *
 * <p><strong>Why {@link SseEmitter} and not WebFlux {@code Flux<ServerSentEvent>}?</strong><br>
 * Spring Cloud Gateway has a known SSE-stall bug (#3833). To avoid it we own the SSE pipe
 * directly in a Spring MVC controller using {@link SseEmitter}. The Flux from
 * {@link OpenAiProvider#stream} is consumed on a virtual-thread-backed subscriber and
 * pushed into the emitter, which Tomcat writes to the client without buffering.
 */
@RestController
@RequestMapping("/v1")
public class ChatCompletionsController {

    private static final Logger log = LoggerFactory.getLogger(ChatCompletionsController.class);

    /** 5-minute timeout; most LLM responses complete well under this. */
    private static final long SSE_TIMEOUT_MS = 5 * 60 * 1_000L;

    private final OpenAiProvider openAiProvider;
    private final ObjectMapper   objectMapper;

    public ChatCompletionsController(OpenAiProvider openAiProvider, ObjectMapper objectMapper) {
        this.openAiProvider = openAiProvider;
        this.objectMapper   = objectMapper;
    }

    /**
     * POST /v1/chat/completions
     *
     * <p>For non-streaming requests returns a {@link ChatCompletionResponse} (JSON).
     * For streaming requests returns an {@link SseEmitter} directly — it must NOT be
     * wrapped in {@link org.springframework.http.ResponseEntity} because Spring MVC's
     * {@code ResponseBodyEmitterReturnValueHandler} is what handles {@code SseEmitter};
     * wrapping it in {@code ResponseEntity} routes it through {@code HttpEntityMethodProcessor}
     * which has no message converter for {@code SseEmitter} and throws
     * {@code HttpMessageNotWritableException}.
     */
    @PostMapping(value = "/chat/completions", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Object chatCompletions(
            @Valid @RequestBody ChatCompletionRequest request,
            jakarta.servlet.http.HttpServletResponse servletResponse) {

        if (request.isStreaming()) {
            log.debug("streaming request model={}", request.model());
            // Set extra headers before handing the response to SseEmitter
            servletResponse.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache");
            servletResponse.setHeader("X-Accel-Buffering", "no");
            return buildSseEmitter(request);
        }

        log.debug("sync request model={}", request.model());
        return openAiProvider.complete(request);
    }

    // ── Private helpers ────────────────────────────────────────────────────────

    private SseEmitter buildSseEmitter(ChatCompletionRequest request) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);

        // Subscribe on the calling virtual thread; Reactor will switch to its own scheduler.
        Disposable subscription = openAiProvider.stream(request)
                .subscribe(
                        chunk -> {
                            try {
                                emitter.send(
                                        SseEmitter.event()
                                                .data(objectMapper.writeValueAsString(chunk)));
                            } catch (JsonProcessingException e) {
                                log.error("JSON serialisation error during SSE stream", e);
                                emitter.completeWithError(e);
                            } catch (IOException e) {
                                // Client disconnected — not an error worth logging at WARN.
                                log.debug("SSE write failed (client likely disconnected): {}", e.getMessage());
                                emitter.completeWithError(e);
                            }
                        },
                        ex -> {
                            log.error("SSE stream error", ex);
                            emitter.completeWithError(ex);
                        },
                        () -> {
                            try {
                                emitter.send(SseEmitter.event().data("[DONE]"));
                                emitter.complete();
                            } catch (IOException e) {
                                log.debug("Could not send [DONE] marker: {}", e.getMessage());
                                emitter.completeWithError(e);
                            }
                        }
                );

        // Cancel the Reactor subscription if the client disconnects before the stream ends.
        emitter.onCompletion(subscription::dispose);
        emitter.onTimeout(subscription::dispose);
        emitter.onError(ex -> subscription.dispose());

        return emitter;
    }
}
