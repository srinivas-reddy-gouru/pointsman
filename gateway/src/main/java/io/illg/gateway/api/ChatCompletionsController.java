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
import io.illg.gateway.config.RoutingProperties;
import io.illg.gateway.exception.ModelAccessDeniedException;
import io.illg.gateway.exception.MissingModelException;
import io.illg.gateway.identity.ApiKeyAuthentication;
import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.ratelimit.Admission;
import io.illg.gateway.ratelimit.RateLimitDeniedException;
import io.illg.gateway.ratelimit.RateLimitGateway;
import io.illg.gateway.ratelimit.RateLimitLease;
import io.illg.gateway.ratelimit.TokenEstimator;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import java.math.BigDecimal;
import io.illg.gateway.observability.ProviderCallLogger;
import io.illg.gateway.observability.RequestCorrelationFilter;
import io.illg.gateway.routing.ModelResolver;
import io.illg.gateway.routing.ModelRouter;
import io.illg.gateway.routing.RequestProfile;
import io.illg.gateway.routing.RoutingMode;
import io.illg.gateway.tenancy.KeyLimitEnforcer;
import io.illg.gateway.tenancy.PricingProperties;
import io.illg.gateway.tenancy.UsageRecorder;
import io.illg.gateway.tenancy.VirtualKeyAuthentication;
import io.illg.gateway.tenancy.VirtualKeyPrincipal;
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
import io.illg.gateway.routing.bandit.BanditStrategy;
import io.illg.gateway.routing.bandit.RewardReporter;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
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
    private final ModelResolver          modelResolver;
    private final RoutingProperties      routing;
    private final ObjectMapper           objectMapper;
    private final ProviderCallLogger     auditLogger;
    private final CacheService           cacheService;
    private final StreamingCacheReplayer streamReplayer;
    private final GuardrailService       guardrailService;
    private final UsageRecorder          usageRecorder;
    private final KeyLimitEnforcer       keyLimitEnforcer;
    private final boolean                streamingCacheEnabled;
    private final io.illg.gateway.routing.SemanticGroupRouter semanticGroupRouter;
    private final RewardReporter         rewardReporter;   // null when bandit disabled
    // New rate-limit path — active only when the identity-resolver flag is on (ApiKeyAuthentication present).
    private final ObjectProvider<RateLimitGateway> rateLimitGateway;   // empty when Redis disabled
    private final TokenEstimator         tokenEstimator;
    private final PricingProperties      pricing;            // per-model input/output rates
    private final BigDecimal             pricePer1kTokens;   // flat fallback for models with no configured rate

    public ChatCompletionsController(ModelRouter router,
                                     ModelResolver modelResolver,
                                     RoutingProperties routing,
                                     ObjectMapper objectMapper,
                                     ProviderCallLogger auditLogger,
                                     CacheService cacheService,
                                     StreamingCacheReplayer streamReplayer,
                                     GuardrailService guardrailService,
                                     UsageRecorder usageRecorder,
                                     KeyLimitEnforcer keyLimitEnforcer,
                                     @Value("${illg.cache.streaming.enabled:true}") boolean streamingCacheEnabled,
                                     io.illg.gateway.routing.SemanticGroupRouter semanticGroupRouter,
                                     Optional<RewardReporter> rewardReporter,
                                     ObjectProvider<RateLimitGateway> rateLimitGateway,
                                     TokenEstimator tokenEstimator,
                                     PricingProperties pricing,
                                     @Value("${illg.ratelimit.budget.price-per-1k-tokens:0.0}") BigDecimal pricePer1kTokens) {
        this.router                = router;
        this.modelResolver         = modelResolver;
        this.routing               = routing;
        this.objectMapper          = objectMapper;
        this.auditLogger           = auditLogger;
        this.cacheService          = cacheService;
        this.streamReplayer        = streamReplayer;
        this.guardrailService      = guardrailService;
        this.usageRecorder         = usageRecorder;
        this.keyLimitEnforcer      = keyLimitEnforcer;
        this.streamingCacheEnabled = streamingCacheEnabled;
        this.semanticGroupRouter   = semanticGroupRouter;
        this.rewardReporter        = rewardReporter.orElse(null);
        this.rateLimitGateway      = rateLimitGateway;
        this.tokenEstimator        = tokenEstimator;
        this.pricing               = pricing;
        this.pricePer1kTokens      = pricePer1kTokens;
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
            @RequestHeader(value = "X-Routing-Mode", required = false) String routingModeHeader,
            @RequestHeader Map<String, String> allHeaders,
            jakarta.servlet.http.HttpServletResponse servletResponse) {

        // Front-door model resolution: map a deprecated / typo / versioned / unknown / ABSENT model to a
        // routable target before anything downstream (allow-list, budget, cache, routing) sees it — so the
        // gateway never errors on an unfamiliar name. Echoed via X-Resolved-Model so it's never silent.
        boolean modelWasBlank = request.model() == null || request.model().isBlank();
        ModelResolver.Resolution resolved = modelResolver.resolve(request.model());
        if (modelWasBlank && routing.smartRoutingEnabled()) {
            // Smart routing supersedes the static default-tier for blank-model requests: pick the tier
            // based on request signals (token count, images, message depth) rather than one static default.
            request = handleBlankModel(request, routingModeHeader, servletResponse);
        } else if (resolved.reason() == ModelResolver.Reason.BLANK) {
            // Smart routing disabled and no default tier → callers must supply a model.
            throw new MissingModelException();
        } else {
            if (resolved.rewritten()) {
                String from = (resolved.original() == null || resolved.original().isBlank())
                        ? "no model specified" : "\"" + resolved.original() + "\"";
                log.info("model resolved: {} → '{}' ({})", from, resolved.model(), resolved.reason());
                servletResponse.setHeader("X-Resolved-Model",
                        resolved.model() + " (" + resolved.reason().name().toLowerCase(Locale.ROOT) + " from " + from + ")");
                request = request.withModel(resolved.model());
            }
            if (resolved.preferredProvider() != null) {
                MDC.put(ModelRouter.PREFERRED_PROVIDER, resolved.preferredProvider());  // soft in-family preference
            }
        }

        auditLogger.logRequest(request);

        // Per-request overrides (null → configured defaults): how temperature > 0 is cached, and how
        // multi-turn conversation context is embedded/scoped.
        TemperatureMode tempMode = TemperatureMode.parse(temperatureModeHeader);
        ContextMode ctxMode = ContextMode.parse(contextModeHeader);

        // Data-plane identity + rate limits — two mutually-exclusive paths, chosen by which auth filter ran:
        //   • NEW (identity-resolver flag ON): ApiKeyAuthentication carries the resolved IdentityBundle,
        //     read ONCE here → allowed_models (403) + the multi-dimension RateLimitGateway (429). No re-resolve.
        //   • LEGACY (flag OFF): VirtualKeyAuthentication → per-key allow-list + KeyLimitEnforcer. UNTOUCHED.
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        RateLimitGateway gateway = rateLimitGateway.getIfAvailable();
        VirtualKeyPrincipal key;
        String tenantId;
        RateLimitLease lease = null;
        IdentityBundle bundle = null;   // new-path identity; threaded to the reconcile point for the usage write
        if (auth instanceof ApiKeyAuthentication apiKeyAuth && gateway != null) {
            key = null;                                      // new-path identity is the bundle, not a principal
            bundle = apiKeyAuth.identity();                  // read ONCE — never re-resolved downstream
            if (!bundle.allowsModel(request.model())) {
                throw new ModelAccessDeniedException(request.model());   // 403 — before any admit
            }
            long estPrompt = tokenEstimator.promptEstimate(request);          // counted from message content
            long estOutput = tokenEstimator.outputEstimate(request);          // max_tokens (512 default)
            Admission admission = gateway.admit(bundle, request.model(),
                    request.isStreaming() ? "stream" : "chat", estPrompt + estOutput,
                    costOf(request.model(), estPrompt, estOutput), requestId());
            if (!admission.allowed()) {
                throw new RateLimitDeniedException(admission.dimension(), admission.scope(),
                        admission.rpmRemaining(), admission.tpmRemaining());   // 429 (headers set by the handler)
            }
            lease = admission.lease();                        // reconcile + release after the provider call
            tenantId = tenantScope(bundle);
            // Emit remaining-quota headers SYNCHRONOUSLY now (reserve-time values), BEFORE any streaming
            // response commits and regardless of response path — so streaming / cache-hit / replay / sync all
            // carry them (avoids LiteLLM #27748, where a post-call hook silently dropped them on streaming).
            emitRemainingHeaders(servletResponse, admission.rpmRemaining(), admission.tpmRemaining());
        } else {
            key = currentKey();
            if (key != null && !key.allowsModel(request.model())) {
                throw new ModelAccessDeniedException(request.model());
            }
            keyLimitEnforcer.enforce(key, request.model());
            tenantId = resolveTenantId(key);
        }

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
                ChatCompletionResponse full = completeGuarded(req, tenantId, cc, tempMode, ctxMode,
                        servletResponse, gOverride, allHeaders);
                String bufferedDecisionId = BanditStrategy.currentDecisionId();
                Long bufferedStartMs      = BanditStrategy.callStartMs();
                BanditStrategy.clearDecisionId();
                auditLogger.logResponse(req, full, 0);
                recordUsage(key, full, wasCacheHit(servletResponse));
                reportReward(bufferedDecisionId, bufferedStartMs, full, wasCacheHit(servletResponse));
                // synchronous exit (buffered replay) → reconcile + release + record now
                reconcileAndRelease(lease, bundle, full, wasCacheHit(servletResponse));
                return streamReplayer.replay(full);
            }

            if (streamingCacheEnabled) {
                CacheResult cached = cacheService.lookup(req, tenantId, cc, tempMode, ctxMode);
                if (cached.hit()) {
                    setCacheHeaders(servletResponse, cached);
                    auditLogger.logResponse(req, cached.response(), 0);
                    recordUsage(key, cached.response(), true);
                    // synchronous exit (cache hit) → reconcile + release + record (cost 0, no provider spend)
                    reconcileAndRelease(lease, bundle, cached.response(), true);
                    return streamReplayer.replay(cached.response());
                }
                servletResponse.setHeader("X-Cache", "MISS");
                return buildSseEmitter(req, tenantId, cc, tempMode, ctxMode, key, lease, bundle, allHeaders);
            }
            return buildSseEmitter(req, null, null, null, null, key, lease, bundle, allHeaders);
        }

        log.debug("sync request model={}", req.model());
        long start = System.currentTimeMillis();
        boolean reconciled = false;
        try {
            ChatCompletionResponse response = completeGuarded(req, tenantId, cc, tempMode, ctxMode,
                    servletResponse, gOverride, allHeaders);
            long elapsed = System.currentTimeMillis() - start;
            String syncDecisionId = BanditStrategy.currentDecisionId();
            Long   syncStartMs    = BanditStrategy.callStartMs();
            BanditStrategy.clearDecisionId();
            auditLogger.logResponse(req, response, elapsed);
            recordUsage(key, response, wasCacheHit(servletResponse));
            reportReward(syncDecisionId, syncStartMs, response, wasCacheHit(servletResponse));
            if (lease != null) {
                boolean hit = wasCacheHit(servletResponse);   // a cache hit drew no provider tokens/cost
                long tokens = hit ? 0L : actualTokens(response);
                BigDecimal cost = hit ? BigDecimal.ZERO : costOf(response);   // computed ONCE — counter = ledger
                lease.reconcile(tokens, cost);                // real usage; zero on a hit
                reconciled = true;
                recordNewPathUsage(bundle, response, cost, hit);   // durable ledger write (async), same cost value
            }
            return response;
        } finally {
            if (lease != null) {
                if (!reconciled) {
                    lease.reconcile(0, BigDecimal.ZERO);   // error path → refund the estimate
                }
                lease.release();                           // release fires on success AND error
            }
        }
    }

    /**
     * Handles a request with no model (BLANK reason from the resolver). Priority order:
     * <ol>
     *   <li>Semantic routing — if any groups have {@code description:} fields, pick the one whose
     *       description best matches the user's prompt (cosine similarity ≥ threshold).</li>
     *   <li>Tier-based smart routing — uses request signals (token count, images, message depth)
     *       to pick a configured tier ({@code defaultTier} / {@code balancedTier} / {@code qualityTier}).</li>
     * </ol>
     * Throws {@link MissingModelException} (400) when smart routing is disabled or no tier is configured.
     */
    private ChatCompletionRequest handleBlankModel(ChatCompletionRequest request,
                                                   String routingModeHeader,
                                                   jakarta.servlet.http.HttpServletResponse servletResponse) {
        if (!routing.smartRoutingEnabled()) {
            throw new MissingModelException();
        }

        // 1. Try semantic routing first
        if (semanticGroupRouter != null && request.messages() != null) {
            java.util.Optional<io.illg.gateway.routing.SemanticGroupRouter.SemanticMatch> match =
                    semanticGroupRouter.resolveGroup(request.messages());
            if (match.isPresent()) {
                String group = match.get().groupName();
                double score = match.get().score();
                log.info("semantic routing: matched group '{}' (score={})", group, score);
                servletResponse.setHeader("X-Resolved-Model", group + " (semantic)");
                servletResponse.setHeader("X-Semantic-Group", group);
                servletResponse.setHeader("X-Semantic-Score", String.format(Locale.ROOT, "%.4f", score));
                return request.withModel(group);
            }
        }

        // 2. Fall back to tier-based smart routing
        RequestProfile profile = RequestProfile.of(request);
        RoutingMode mode = RoutingMode.parse(routingModeHeader);
        if (mode == null) mode = profile.suggestedMode();

        String tierName = routing.tierFor(mode);
        if (tierName == null) {
            throw new MissingModelException();
        }
        log.info("smart routing: no model provided, {} tokens, {} msgs → {} mode → tier '{}'",
                profile.estimatedTokens(), profile.messageCount(), mode, tierName);
        MDC.put("illg-routing-mode", mode.name().toLowerCase(Locale.ROOT));
        servletResponse.setHeader("X-Routing-Mode", mode.name().toLowerCase(Locale.ROOT));
        servletResponse.setHeader("X-Resolved-Model", tierName + " (smart:" + mode.name().toLowerCase(Locale.ROOT) + ")");
        return request.withModel(tierName);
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
                                                   GuardrailOverride gOverride,
                                                   Map<String, String> requestHeaders) {
        CacheResult cached = cacheService.lookup(req, tenantId, cc, tempMode, ctxMode);
        if (cached.hit()) {
            setCacheHeaders(servletResponse, cached);
            return guardrailService.applyOutput(cached.response(), req, tenantId, gOverride);
        }
        servletResponse.setHeader("X-Cache", "MISS");
        return cacheService.computeWithSingleFlight(req, tenantId, cc, tempMode, ctxMode,
                () -> guardrailService.applyOutput(
                        router.complete(req, requestHeaders), req, tenantId, gOverride));
    }

    private static void setCacheHeaders(jakarta.servlet.http.HttpServletResponse servletResponse, CacheResult cached) {
        servletResponse.setHeader("X-Cache", cached.source());
        if ("HIT-L2".equals(cached.source())) {
            servletResponse.setHeader("X-Cache-Similarity",
                    String.format(Locale.ROOT, "%.4f", cached.similarity()));
        }
    }

    /**
     * Resolves the tenant scope for cache keys. When a virtual key authenticated the request its
     * tenant is authoritative; otherwise (anonymous requests, allowed only when
     * {@code illg.auth.require-virtual-key=false}) we fall back to the MDC and finally to the
     * {@code "_anon"} placeholder — so the tenant prefix is never absent (build-plan invariant #2).
     */
    private static String resolveTenantId(VirtualKeyPrincipal key) {
        if (key != null) {
            return key.tenantId();
        }
        String t = MDC.get(RequestCorrelationFilter.MDC_TENANT_ID);
        return (t == null || t.isBlank()) ? "_anon" : t;
    }

    /** The virtual-key identity for the current request, or {@code null} if the request is anonymous. */
    private static VirtualKeyPrincipal currentKey() {
        var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        return (auth instanceof VirtualKeyAuthentication vka) ? vka.principal() : null;
    }

    /** Records a billable usage event for an authenticated request (async, fail-safe; no-op if anonymous). */
    private void recordUsage(VirtualKeyPrincipal key, ChatCompletionResponse response, boolean cacheHit) {
        if (key == null || response == null) {
            return;
        }
        usageRecorder.record(key, response.model(), response.usage(), cacheHit);
    }

    /**
     * Fires an async bandit reward update.  No-op when: bandit is disabled (rewardReporter null),
     * no bandit decision was made (decisionId null), or the response was a cache hit (the bandit
     * never selected a provider for a cache hit, so startMs would be null too).
     */
    private void reportReward(String decisionId, Long banditStartMs,
                               ChatCompletionResponse response, boolean cacheHit) {
        if (rewardReporter == null || decisionId == null || cacheHit || response == null) {
            return;
        }
        long latencyMs = banditStartMs != null
                ? System.currentTimeMillis() - banditStartMs
                : 0L;
        String finishReason = (response.choices() != null && !response.choices().isEmpty())
                ? response.choices().get(0).finishReason()
                : null;
        rewardReporter.reportAsync(decisionId, latencyMs, response.model(),
                response.usage(), finishReason);
    }

    /**
     * Overload that accepts a pre-computed latency (streaming path where elapsed is already known).
     */
    private void reportReward(String decisionId, long latencyMs,
                               ChatCompletionResponse response, boolean cacheHit) {
        if (rewardReporter == null || decisionId == null || cacheHit || response == null) {
            return;
        }
        String finishReason = (response.choices() != null && !response.choices().isEmpty())
                ? response.choices().get(0).finishReason()
                : null;
        rewardReporter.reportAsync(decisionId, latencyMs, response.model(),
                response.usage(), finishReason);
    }

    /** Whether the response was served from the semantic cache, read back from the {@code X-Cache} header. */
    private static boolean wasCacheHit(jakarta.servlet.http.HttpServletResponse servletResponse) {
        String header = servletResponse.getHeader("X-Cache");
        return header != null && header.startsWith("HIT");
    }

    // ── New rate-limit path helpers (active only when ApiKeyAuthentication is present) ──────────────

    /** Reconcile a lease to the response's real usage, release it, and write the durable usage row. No-op
     *  on the legacy path (null lease / null bundle). Used on the synchronous exits (sync + replays); the
     *  streaming path uses {@code doFinally}. */
    private void reconcileAndRelease(RateLimitLease lease, IdentityBundle bundle,
                                     ChatCompletionResponse response, boolean cacheHit) {
        if (lease != null) {
            // A cache hit drew no provider tokens/cost → no TPM/budget draw: reconcile to zero, refunding the
            // reserve. Matches the legacy path (UsageRecorder charges 0 for a hit) and keeps the live counter
            // in step with the ledger row (also 0), so the two never diverge on cache hits.
            long tokens = cacheHit ? 0L : actualTokens(response);
            BigDecimal cost = cacheHit ? BigDecimal.ZERO : costOf(response);   // computed ONCE — counter = ledger
            lease.reconcile(tokens, cost);
            lease.release();
            recordNewPathUsage(bundle, response, cost, cacheHit);
            return;
        }
        recordNewPathUsage(bundle, response, cacheHit ? BigDecimal.ZERO : costOf(response), cacheHit);
    }

    /** Persists the durable {@code usage_events} row for a new-path request (async, fail-safe). {@code cost}
     *  is the SAME value the budget counter was reconciled with — passed in, never recomputed — so the
     *  ledger oracle and the live counter agree by construction. No-op on the legacy path (null bundle). */
    private void recordNewPathUsage(IdentityBundle bundle, ChatCompletionResponse response,
                                    BigDecimal cost, boolean cacheHit) {
        if (bundle == null || response == null) {
            return;
        }
        usageRecorder.recordNewPath(bundle, response.model(), response.usage(), cost, cacheHit);
    }

    /** Per-model cost from the response's routed model + actual usage split. */
    private BigDecimal costOf(ChatCompletionResponse response) {
        if (response == null || response.usage() == null) {
            return BigDecimal.ZERO;
        }
        return costOf(response.model(), response.usage().promptTokens(), response.usage().completionTokens());
    }

    /** Cost in USD: the model's {@link PricingProperties} input/output rates when configured; otherwise the
     *  flat {@code price-per-1k-tokens} fallback over the total. A {@code 0} flat price yields {@code ZERO}
     *  for unlisted models (budget wired but not priced). */
    private BigDecimal costOf(String model, long promptTokens, long completionTokens) {
        if (model != null && pricing.models().containsKey(model)) {
            return pricing.cost(model, (int) promptTokens, (int) completionTokens);
        }
        long totalTokens = promptTokens + completionTokens;
        if (pricePer1kTokens.signum() == 0 || totalTokens <= 0) {
            return BigDecimal.ZERO;
        }
        return pricePer1kTokens.multiply(BigDecimal.valueOf(totalTokens))
                .divide(BigDecimal.valueOf(1000), 6, java.math.RoundingMode.HALF_UP);
    }

    private static long actualTokens(ChatCompletionResponse response) {
        return response != null && response.usage() != null ? response.usage().totalTokens() : 0L;
    }

    /** Tenant scope for the new path: org, else key, else anon — preserves the cache-namespace invariant (#2). */
    private static String tenantScope(IdentityBundle bundle) {
        if (bundle.orgId() != null) {
            return bundle.orgId().toString();
        }
        if (bundle.keyId() != null) {
            return bundle.keyId().toString();
        }
        return "_anon";
    }

    /** A unique id for this request, used as the concurrency-gauge member (admit ↔ release). */
    private static String requestId() {
        return java.util.UUID.randomUUID().toString();
    }

    /**
     * Sets {@code X-RateLimit-Remaining-{Requests,Tokens}} from the gateway decision — omitting a metric
     * that is unlimited ({@link Long#MAX_VALUE}) or unknown ({@code < 0}). Called synchronously before the
     * response commits, so it lands on streaming, cache-hit, replay, and sync alike.
     */
    private static void emitRemainingHeaders(jakarta.servlet.http.HttpServletResponse resp,
                                             long rpmRemaining, long tpmRemaining) {
        if (rpmRemaining >= 0 && rpmRemaining < Long.MAX_VALUE) {
            resp.setHeader("X-RateLimit-Remaining-Requests", Long.toString(rpmRemaining));
        }
        if (tpmRemaining >= 0 && tpmRemaining < Long.MAX_VALUE) {
            resp.setHeader("X-RateLimit-Remaining-Tokens", Long.toString(tpmRemaining));
        }
    }

    // ── Private helpers ────────────────────────────────────────────────────────

    /**
     * Streams from the provider. When {@code tenantId} is non-null (streaming cache enabled, miss path),
     * each chunk is also accumulated and the assembled answer is stored on <em>successful</em> completion
     * — never on error or client cancel, so partial streams are never cached. Storage is fail-open.
     */
    private SseEmitter buildSseEmitter(ChatCompletionRequest request, String tenantId,
                                       CacheService.CacheControl cc, TemperatureMode tempMode,
                                       ContextMode ctxMode, VirtualKeyPrincipal key,
                                       RateLimitLease lease, IdentityBundle bundle, Map<String, String> requestHeaders) {
        SseEmitter emitter       = new SseEmitter(SSE_TIMEOUT_MS);
        AtomicLong startMs       = new AtomicLong(System.currentTimeMillis());
        AtomicInteger chunkCount = new AtomicInteger(0);
        StreamAccumulator accumulator = tenantId != null ? new StreamAccumulator() : null;

        final Map<String, String> mdcSnapshot = MDC.getCopyOfContextMap();

        auditLogger.logStreamStart(request);

        // BanditStrategy.select() fires synchronously inside router.stream() (during Flux construction,
        // before any subscription).  We capture the decision_id here — after the routing decision is
        // made but before the actual HTTP call to the provider starts — so the onComplete callback can
        // report the reward even though it runs on a different thread.
        reactor.core.publisher.Flux<io.illg.gateway.api.dto.ChatChunk> streamFlux =
                router.stream(request, requestHeaders);
        final String streamDecisionId = BanditStrategy.currentDecisionId();
        final long   streamBanditStart = BanditStrategy.callStartMs() != null
                ? BanditStrategy.callStartMs() : startMs.get();
        BanditStrategy.clearDecisionId();

        Disposable subscription = streamFlux
                .doFinally(signalType -> {
                    // Fires exactly once on ON_COMPLETE (clean), ON_ERROR (provider), or CANCEL. A client
                    // socket abort → emitter terminal callback → subscription.dispose() → CANCEL propagates
                    // HERE, so the concurrency slot is released by the PRIMARY path, not the eviction backstop.
                    // Assemble the (possibly partial, on abort) response ONCE; reconcile and the ledger
                    // write share its tokens + cost so the counter and the ledger agree by construction.
                    ChatCompletionResponse assembled =
                            accumulator != null && accumulator.hasContent() ? accumulator.toResponse() : null;
                    long tokens = actualTokens(assembled);
                    BigDecimal cost = costOf(assembled);
                    if (lease != null) {
                        lease.reconcile(tokens, cost);   // real usage on complete; partial on abort/error
                        lease.release();
                    }
                    if (assembled != null) {
                        recordNewPathUsage(bundle, assembled, cost, false);   // durable ledger write (async)
                    }
                })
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
                                long streamElapsed = System.currentTimeMillis() - startMs.get();
                                auditLogger.logStreamEnd(request, streamElapsed, chunkCount.get());
                                emitter.send(SseEmitter.event().data("[DONE]"));
                                emitter.complete();
                                // Stream finished cleanly → write-through the assembled answer (fail-open).
                                if (accumulator != null && accumulator.hasContent()) {
                                    ChatCompletionResponse assembled = accumulator.toResponse();
                                    cacheService.store(request, assembled, tenantId, cc, tempMode, ctxMode);
                                    recordUsage(key, assembled, false);
                                    // Bandit reward: use full stream duration as the latency signal.
                                    long banditLatency = System.currentTimeMillis() - streamBanditStart;
                                    reportReward(streamDecisionId, banditLatency, assembled, false);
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
