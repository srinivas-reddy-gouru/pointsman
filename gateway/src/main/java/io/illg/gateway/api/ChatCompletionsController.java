package io.illg.gateway.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.cache.CacheResult;
import io.illg.gateway.cache.CacheService;
import io.illg.gateway.cache.ContextMode;
import io.illg.gateway.cache.TemperatureMode;
import io.illg.gateway.guardrail.GuardrailOverride;
import io.illg.gateway.guardrail.GuardrailService;
import io.illg.gateway.observability.ProviderCallLogger;
import io.illg.gateway.observability.RequestCorrelationFilter;
import io.illg.gateway.routing.ModelRouter;
import io.illg.gateway.streaming.StreamAccumulator;
import io.illg.gateway.streaming.StreamingCacheReplayer;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;

import java.io.IOException;
import java.util.Locale;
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

    private final ModelRouter            router;
    private final ObjectMapper           objectMapper;
    private final ProviderCallLogger     auditLogger;
    private final CacheService           cacheService;
    private final StreamingCacheReplayer streamReplayer;
    private final GuardrailService       guardrailService;
    private final boolean                streamingCacheEnabled;

    public ChatCompletionsController(ModelRouter router,
                                     ObjectMapper objectMapper,
                                     ProviderCallLogger auditLogger,
                                     CacheService cacheService,
                                     StreamingCacheReplayer streamReplayer,
                                     GuardrailService guardrailService,
                                     @Value("${illg.cache.streaming.enabled:true}") boolean streamingCacheEnabled) {
        this.router                = router;
        this.objectMapper          = objectMapper;
        this.auditLogger           = auditLogger;
        this.cacheService          = cacheService;
        this.streamReplayer        = streamReplayer;
        this.guardrailService      = guardrailService;
        this.streamingCacheEnabled = streamingCacheEnabled;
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
            @RequestHeader(value = "X-Cache-Control", required = false) String cacheControlHeader,
            @RequestHeader(value = "X-Cache-Temperature-Mode", required = false) String temperatureModeHeader,
            @RequestHeader(value = "X-Cache-Context-Mode", required = false) String contextModeHeader,
            @RequestHeader(value = "X-Guardrails", required = false) String guardrailsHeader,
            jakarta.servlet.http.HttpServletResponse servletResponse) {

        auditLogger.logRequest(request);

        // Per-request overrides (null → configured defaults): how temperature > 0 is cached, and how
        // multi-turn conversation context is embedded/scoped.
        TemperatureMode tempMode = TemperatureMode.parse(temperatureModeHeader);
        ContextMode ctxMode = ContextMode.parse(contextModeHeader);
        String tenantId = resolveTenantId();

        // Per-request guardrail skip list (X-Guardrails). resolveOverride gates it behind the operator
        // opt-out flag, so an untrusted caller can't bypass guardrails when it's not allowed.
        GuardrailOverride gOverride = guardrailService.resolveOverride(GuardrailOverride.parse(guardrailsHeader));

        // INPUT guardrails (both streaming and non-streaming): may throw GuardrailViolationException
        // (→ OpenAI-shaped 400) or return a redacted request to proceed with.
        final ChatCompletionRequest req = guardrailService.applyInput(request, tenantId, gOverride);
        CacheService.CacheControl cc = CacheService.CacheControl.parse(cacheControlHeader);

        if (req.isStreaming()) {
            log.debug("streaming request model={}", req.model());
            servletResponse.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache");
            servletResponse.setHeader("X-Accel-Buffering", "no");

            // A-G3: an enforcing OUTPUT guardrail that redacts/blocks can't run on a live stream — so
            // buffer the full (guarded) response and replay it as SSE instead of streaming live.
            if (guardrailService.requiresStreamBuffering(gOverride)) {
                log.debug("enforcing output guardrail active → buffer-and-replay this stream");
                ChatCompletionResponse full = completeGuarded(req, tenantId, cc, tempMode, ctxMode, servletResponse, gOverride);
                auditLogger.logResponse(req, full, 0);
                return streamReplayer.replay(full);
            }

            if (streamingCacheEnabled) {
                // A stream hit can be served from any cached answer (transport-agnostic key): replay it
                // as SSE chunks. On a miss, tee the provider stream → forward + accumulate → store.
                CacheResult cached = cacheService.lookup(req, tenantId, cc, tempMode, ctxMode);
                if (cached.hit()) {
                    setCacheHeaders(servletResponse, cached);
                    auditLogger.logResponse(req, cached.response(), 0);
                    return streamReplayer.replay(cached.response());
                }
                servletResponse.setHeader("X-Cache", "MISS");
                return buildSseEmitter(req, tenantId, cc, tempMode, ctxMode);
            }
            return buildSseEmitter(req, null, null, null, null); // streaming cache disabled — passthrough
        }

        log.debug("sync request model={}", req.model());
        long start = System.currentTimeMillis();
        ChatCompletionResponse response = completeGuarded(req, tenantId, cc, tempMode, ctxMode, servletResponse, gOverride);
        long elapsed = System.currentTimeMillis() - start;
        auditLogger.logResponse(req, response, elapsed);
        return response;
    }

    /**
     * Cache lookup → provider compute, with OUTPUT guardrails applied <em>inside</em> the compute (so the
     * cached/stored copy is already guarded — audit A-G2) and re-applied on a cache hit (in case rules
     * changed since it was stored). Returns the final response; throws {@link
     * io.illg.gateway.guardrail.GuardrailViolationException} if an enforcing output guardrail blocks.
     */
    private ChatCompletionResponse completeGuarded(ChatCompletionRequest req, String tenantId,
                                                   CacheService.CacheControl cc, TemperatureMode tempMode,
                                                   ContextMode ctxMode,
                                                   jakarta.servlet.http.HttpServletResponse servletResponse,
                                                   GuardrailOverride gOverride) {
        CacheResult cached = cacheService.lookup(req, tenantId, cc, tempMode, ctxMode);
        if (cached.hit()) {
            setCacheHeaders(servletResponse, cached);
            return guardrailService.applyOutput(cached.response(), req, tenantId, gOverride);
        }
        servletResponse.setHeader("X-Cache", "MISS");
        // Single-flight shares one provider call; OUTPUT guardrails run inside the supplier so the
        // write-through stored response is already redacted/guarded (not the raw provider response).
        return cacheService.computeWithSingleFlight(req, tenantId, cc, tempMode, ctxMode,
                () -> guardrailService.applyOutput(router.complete(req), req, tenantId, gOverride));
    }

    private static void setCacheHeaders(jakarta.servlet.http.HttpServletResponse servletResponse, CacheResult cached) {
        servletResponse.setHeader("X-Cache", cached.source());
        if ("HIT-L2".equals(cached.source())) {
            servletResponse.setHeader("X-Cache-Similarity",
                    String.format(Locale.ROOT, "%.4f", cached.similarity()));
        }
    }

    /**
     * Resolves the tenant scope for cache keys from the MDC. Until auth lands (Week 4),
     * {@link RequestCorrelationFilter} leaves the tenant blank, so we use the {@code "_anon"}
     * placeholder — the tenant prefix is never absent (build-plan invariant #2).
     */
    private static String resolveTenantId() {
        String t = MDC.get(RequestCorrelationFilter.MDC_TENANT_ID);
        return (t == null || t.isBlank()) ? "_anon" : t;
    }

    // ── Private helpers ────────────────────────────────────────────────────────

    /**
     * Streams from the provider. When {@code tenantId} is non-null (streaming cache enabled, miss path),
     * each chunk is also accumulated and the assembled answer is stored on <em>successful</em> completion
     * — never on error or client cancel, so partial streams are never cached. Storage is fail-open.
     */
    private SseEmitter buildSseEmitter(ChatCompletionRequest request, String tenantId,
                                       CacheService.CacheControl cc, TemperatureMode tempMode,
                                       ContextMode ctxMode) {
        SseEmitter emitter       = new SseEmitter(SSE_TIMEOUT_MS);
        AtomicLong startMs       = new AtomicLong(System.currentTimeMillis());
        AtomicInteger chunkCount = new AtomicInteger(0);
        StreamAccumulator accumulator = tenantId != null ? new StreamAccumulator() : null;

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
                                if (accumulator != null) {
                                    accumulator.add(chunk); // tee: buffer for the cache while forwarding
                                }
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
                                // Stream finished cleanly → write-through the assembled answer (fail-open).
                                if (accumulator != null && accumulator.hasContent()) {
                                    cacheService.store(request, accumulator.toResponse(), tenantId, cc, tempMode, ctxMode);
                                }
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
