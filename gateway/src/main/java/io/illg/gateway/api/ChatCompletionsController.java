package io.illg.gateway.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.observability.ProviderCallLogger;
import io.illg.gateway.routing.ModelRouter;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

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
 * Spring Cloud Gateway has a known SSE-stall bug (#3833). Returning {@code SseEmitter}
 * directly from a Spring MVC method uses {@code ResponseBodyEmitterReturnValueHandler}
 * which writes events straight to the Tomcat socket. Wrapping in {@code ResponseEntity}
 * would route through {@code HttpEntityMethodProcessor} (no converter for SseEmitter →
 * {@code HttpMessageNotWritableException}).
 *
 * <p>All routing (provider selection + fallback chain) is delegated to {@link ModelRouter}.
 */
@RestController
@RequestMapping("/v1")
public class ChatCompletionsController {

    private static final Logger log = LoggerFactory.getLogger(ChatCompletionsController.class);

    /** 5-minute timeout; most LLM responses complete well under this. */
    private static final long SSE_TIMEOUT_MS = 5 * 60 * 1_000L;

    private final ModelRouter        router;
    private final ObjectMapper       objectMapper;
    private final ProviderCallLogger auditLogger;

    public ChatCompletionsController(ModelRouter router,
                                     ObjectMapper objectMapper,
                                     ProviderCallLogger auditLogger) {
        this.router       = router;
        this.objectMapper = objectMapper;
        this.auditLogger  = auditLogger;
    }

    /**
     * POST /v1/chat/completions
     *
     * <p>The {@link SseEmitter} is returned directly (not wrapped) so Spring MVC's
     * {@code ResponseBodyEmitterReturnValueHandler} handles it correctly.
     */
    @PostMapping(value = "/chat/completions", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Object chatCompletions(
            @Valid @RequestBody ChatCompletionRequest request,
            jakarta.servlet.http.HttpServletResponse servletResponse) {

        auditLogger.logRequest(request);

        if (request.isStreaming()) {
            log.debug("streaming request model={}", request.model());
            servletResponse.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache");
            servletResponse.setHeader("X-Accel-Buffering", "no");
            return buildSseEmitter(request);
        }

        log.debug("sync request model={}", request.model());
        long start    = System.currentTimeMillis();
        ChatCompletionResponse response = router.complete(request);
        auditLogger.logResponse(request, response, System.currentTimeMillis() - start);
        return response;
    }

    // ── Private helpers ────────────────────────────────────────────────────────

    private SseEmitter buildSseEmitter(ChatCompletionRequest request) {
        SseEmitter emitter       = new SseEmitter(SSE_TIMEOUT_MS);
        AtomicLong startMs       = new AtomicLong(System.currentTimeMillis());
        AtomicInteger chunkCount = new AtomicInteger(0);

        // Capture the MDC context map while we are still on the request thread
        // (RequestCorrelationFilter has already populated requestId / tenantId).
        // Reactor subscription callbacks execute on a different thread and will not
        // inherit this thread's ThreadLocal MDC state — we restore the snapshot
        // manually at the top of each callback and clear it in a finally block.
        final Map<String, String> mdcSnapshot = MDC.getCopyOfContextMap();

        auditLogger.logStreamStart(request);

        Disposable subscription = router.stream(request)
                .subscribe(
                        chunk -> {
                            restoreMdc(mdcSnapshot);
                            try {
                                chunkCount.incrementAndGet();
                                emitter.send(SseEmitter.event()
                                        .data(objectMapper.writeValueAsString(chunk)));
                            } catch (JsonProcessingException e) {
                                log.error("JSON serialisation error during SSE stream", e);
                                emitter.completeWithError(e);
                            } catch (IOException e) {
                                log.debug("SSE write failed (client likely disconnected): {}",
                                        e.getMessage());
                                emitter.completeWithError(e);
                            } finally {
                                MDC.clear();
                            }
                        },
                        ex -> {
                            restoreMdc(mdcSnapshot);
                            try {
                                auditLogger.logError(request, "unknown", ex.getMessage());
                                emitter.completeWithError(ex);
                            } finally {
                                MDC.clear();
                            }
                        },
                        () -> {
                            restoreMdc(mdcSnapshot);
                            try {
                                auditLogger.logStreamEnd(request,
                                        System.currentTimeMillis() - startMs.get(),
                                        chunkCount.get());
                                emitter.send(SseEmitter.event().data("[DONE]"));
                                emitter.complete();
                            } catch (IOException e) {
                                log.debug("Could not send [DONE] marker: {}", e.getMessage());
                                emitter.completeWithError(e);
                            } finally {
                                MDC.clear();
                            }
                        }
                );

        emitter.onCompletion(subscription::dispose);
        emitter.onTimeout(subscription::dispose);
        emitter.onError(ex -> subscription.dispose());

        return emitter;
    }

    /**
     * Restores a previously captured MDC snapshot on the current thread.
     *
     * <p>Called at the start of each Reactor subscriber callback to ensure log
     * lines emitted during SSE streaming carry the same {@code requestId} and
     * {@code tenantId} as the original request thread.
     *
     * @param snapshot the MDC context map captured on the request thread, or
     *                 {@code null} if MDC was empty when the snapshot was taken
     */
    private static void restoreMdc(Map<String, String> snapshot) {
        if (snapshot == null || snapshot.isEmpty()) {
            MDC.clear();
        } else {
            MDC.setContextMap(snapshot);
        }
    }
}
