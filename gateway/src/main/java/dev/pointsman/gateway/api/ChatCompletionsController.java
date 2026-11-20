package dev.pointsman.gateway.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.cache.CacheResult;
import dev.pointsman.gateway.cache.CacheService;
import dev.pointsman.gateway.cache.ContextMode;
import dev.pointsman.gateway.cache.TemperatureMode;
import dev.pointsman.gateway.guardrail.GuardrailOutcome;
import dev.pointsman.gateway.guardrail.GuardrailOverride;
import dev.pointsman.gateway.guardrail.GuardrailService;
import dev.pointsman.gateway.exception.ModelAccessDeniedException;
import dev.pointsman.gateway.exception.MissingModelException;
import dev.pointsman.gateway.exception.NoCapableModelException;
import dev.pointsman.gateway.identity.EffectiveAllowSet;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.pipeline.ExecutionResult;
import dev.pointsman.gateway.routing.PipelineContext;
import dev.pointsman.gateway.routing.Requirements;
import dev.pointsman.gateway.routing.ResolutionOutcome;
import dev.pointsman.gateway.routing.ResolutionPolicy;
import dev.pointsman.gateway.identity.ApiKeyAuthentication;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.pipeline.RequestAdmission;
import dev.pointsman.gateway.ratelimit.ConcurrencyDimension;
import dev.pointsman.gateway.ratelimit.ConcurrencySlot;
import dev.pointsman.gateway.ratelimit.RateLimitDeniedException;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import dev.pointsman.gateway.ratelimit.BudgetGate;
import dev.pointsman.gateway.ratelimit.RequestBudgetGate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import java.math.BigDecimal;
import dev.pointsman.gateway.observability.ProviderCallLogger;
import dev.pointsman.gateway.observability.RequestCorrelationFilter;
import dev.pointsman.gateway.routing.ModelResolver;
import dev.pointsman.gateway.routing.ModelRouter;
import dev.pointsman.gateway.routing.RequestProfile;
import dev.pointsman.gateway.routing.RoutingMode;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.tenancy.UsageRecorder;
import dev.pointsman.gateway.streaming.StreamAccumulator;
import dev.pointsman.gateway.streaming.StreamIdleTimeout;
import dev.pointsman.gateway.streaming.StreamSettlementExecutor;
import dev.pointsman.gateway.streaming.StreamingCacheReplayer;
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
import dev.pointsman.gateway.routing.RoutingOutcome;
import dev.pointsman.gateway.routing.bandit.RewardReporter;

import java.util.List;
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
 *       JSON-serialised {@link dev.pointsman.gateway.api.dto.ChatChunk}; the final line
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
    /** A refused stream's failure row refused by the same journal saturation: one line a minute, not one per stream. */
    private static final dev.pointsman.gateway.observability.RateLimitedLog JOURNAL_REFUSAL_LOG =
            new dev.pointsman.gateway.observability.RateLimitedLog(60_000);
    /** Diagnostic only (follow-up 2): stage timing of journal-admission refusals. Optional, so slices boot without it. */
    private dev.pointsman.gateway.observability.JournalRefusalDiagnostics refusalDiagnostics;

    /** Quality-guarded routing's cache decision and serve disclosure; inert unless pointsman.quality.enabled. */
    private dev.pointsman.gateway.quality.routing.QualityServeDisclosure qualityServe;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setQualityServe(dev.pointsman.gateway.quality.routing.QualityServeDisclosure qualityServe) {
        this.qualityServe = qualityServe;
    }

    /** The cost sampler behind quality profiles with {@code selection: cost} and bandit groups with {@code objective: cost}. */
    private dev.pointsman.gateway.quality.routing.QualityCostSelector qualityCostSelector;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setQualityCostSelector(dev.pointsman.gateway.quality.routing.QualityCostSelector qualityCostSelector) {
        this.qualityCostSelector = qualityCostSelector;
    }

    /** Learning from direct (concrete-model) requests ({@code pointsman.bandit.learn-from-direct}). */
    private dev.pointsman.gateway.routing.bandit.DirectRequestLearning directLearning;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDirectLearning(dev.pointsman.gateway.routing.bandit.DirectRequestLearning directLearning) {
        this.directLearning = directLearning;
    }

    /** The bounded cascade (S7); present only when pointsman.quality.cascade.enabled. */
    private dev.pointsman.gateway.quality.cascade.QualityCascade qualityCascade;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setQualityCascade(dev.pointsman.gateway.quality.cascade.QualityCascade qualityCascade) {
        this.qualityCascade = qualityCascade;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setRefusalDiagnostics(dev.pointsman.gateway.observability.JournalRefusalDiagnostics refusalDiagnostics) {
        this.refusalDiagnostics = refusalDiagnostics;
    }


    /** Default SSE timeout: 5 minutes; most LLM responses complete well under this. */
    private static final long DEFAULT_SSE_TIMEOUT_MS = dev.pointsman.gateway.streaming.StreamingDefaults.SSE_TIMEOUT_MS;

    /** Configurable ({@code pointsman.streaming.sse-timeout-ms}) — a timeout fires the emitter's
     *  onTimeout → subscription.dispose() → CANCEL, the same terminal path as a client abort. */
    @Value("${pointsman.streaming.sse-timeout-ms:" + DEFAULT_SSE_TIMEOUT_MS + "}")
    private long sseTimeoutMs = DEFAULT_SSE_TIMEOUT_MS;

    public long configuredSseTimeoutMs() { return sseTimeoutMs; }

    private final RequestAdmission       requestAdmission;   // the admission stage, extracted
    private final ModelRouter            router;
    private final dev.pointsman.gateway.exception.ProviderExceptionMapper exceptionMapper;
    private final ModelResolver          modelResolver;
    private final ObjectMapper           objectMapper;
    private final ProviderCallLogger     auditLogger;
    private final CacheService           cacheService;

    /** Campaign 73: resolves a route key's generation scope on the admitted snapshot. Setter-injected so the
     *  constructor's many callers are unchanged; absent (fixtures), the direct model's own row is the scope. */
    private dev.pointsman.gateway.routing.GenerationScopes generationScopes;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setGenerationScopes(dev.pointsman.gateway.routing.GenerationScopes generationScopes) {
        this.generationScopes = generationScopes;
    }
    private final StreamingCacheReplayer streamReplayer;
    private final StreamIdleTimeout      streamIdleTimeout;   // NG-1: mid-stream idle timeout (TIME axis)
    private final GuardrailService       guardrailService;
    private final UsageRecorder          usageRecorder;
    private final boolean                streamingCacheEnabled;
    /** GR-2 (Ruling G-A): opt-in {@code guardrail_results} body extension. Default OFF — strict
     *  OpenAI-shape compatibility; the header is the always-on, additive disclosure surface. */
    private final boolean                exposeGuardrailResultsInBody;
    private final RewardReporter         rewardReporter;   // null when bandit disabled
    // THE RULES DECIDE admission; concurrency is the one surviving column dimension (a gauge,
    // not a count over a window - no rule form by ruling).
    private final ObjectProvider<ConcurrencyDimension> concurrencyDimension;   // empty when Redis disabled
    private final dev.pointsman.gateway.ratelimit.LimitRuleEngine limitRuleEngine;
    private final TokenEstimator         tokenEstimator;
    /** The context rule every hop of this request is judged under (September 2026 review). */
    private final dev.pointsman.gateway.routing.ContextAdmissionPolicy admissionPolicy;
    private final ModelRegistry          modelRegistry;      // per-model rates via the snapshot
    private final BigDecimal             pricePer1kTokens;   // flat fallback for models with no configured rate
    private final dev.pointsman.gateway.observability.GatewayTracing tracing;
    // ── Pipeline Spine ① (S2/S3) ──
    private final dev.pointsman.gateway.identity.EffectiveAllowSetCalculator allowSetCalculator;
    private final dev.pointsman.gateway.identity.AllowSetShadow allowSetShadow;
    private final boolean treeDecides;
    private final dev.pointsman.gateway.observability.CachePricingObserver cachePricingObserver;
    private final dev.pointsman.gateway.routing.RequirementsExtractor requirementsExtractor;
    private final io.micrometer.core.instrument.MeterRegistry meters;
    /** Stream settlements run on threads no disposal can interrupt and a shutdown waits for (see buildSseEmitter). */
    private final StreamSettlementExecutor streamSettlement;
    private final ResolutionPolicy.UnknownModel globalUnknownModel;
    private final ResolutionPolicy.OnDenied globalOnDenied;
    // Slice ③ (S4): the per-attempt budget seam. AffordabilityFilter is always present; the budget
    // dimension + oracle are Redis-gated (absent → gate is NONE, matching the no-rate-limit path).
    private final dev.pointsman.gateway.ratelimit.AffordabilityFilter affordabilityFilter;
    private final ObjectProvider<dev.pointsman.gateway.ratelimit.BudgetOracle> budgetOracle;
    private final ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> redisExecutor;   // gate presence = Redis on
    /** The outbound tally the per-provider and per-credential TPM ceilings are measured against.
     *  The SYNC path records inside the router's attempt, where the usage is already in hand; a
     *  stream's usage does not exist until this controller's completion, so the streaming half
     *  records there - the same split B-3 already makes for the budget reconcile. */
    private final dev.pointsman.gateway.routing.ProviderHealthRegistry healthRegistry;

    private final int streamAssemblyMaxChars;
    private final int streamAssemblyMaxToolCalls;

    public ChatCompletionsController(RequestAdmission requestAdmission,
                                     ModelRouter router,
                                     dev.pointsman.gateway.exception.ProviderExceptionMapper exceptionMapper,
                                     ModelResolver modelResolver,
                                     ObjectMapper objectMapper,
                                     ProviderCallLogger auditLogger,
                                     CacheService cacheService,
                                     StreamingCacheReplayer streamReplayer,
                                     StreamIdleTimeout streamIdleTimeout,
                                     GuardrailService guardrailService,
                                     UsageRecorder usageRecorder,
                                     @Value("${pointsman.cache.streaming.enabled:true}") boolean streamingCacheEnabled,
                                     Optional<RewardReporter> rewardReporter,
                                     ObjectProvider<ConcurrencyDimension> concurrencyDimension,
                                     dev.pointsman.gateway.ratelimit.LimitRuleEngine limitRuleEngine,
                                     TokenEstimator tokenEstimator,
                                     dev.pointsman.gateway.routing.ContextAdmissionPolicy admissionPolicy,
                                     ModelRegistry modelRegistry,
                                     dev.pointsman.gateway.observability.GatewayTracing tracing,
                                     dev.pointsman.gateway.identity.EffectiveAllowSetCalculator allowSetCalculator,
                                     dev.pointsman.gateway.identity.AllowSetShadow allowSetShadow,
                                     @Value("${pointsman.datapath.tree.enabled:false}") boolean treeDecides,
                                     dev.pointsman.gateway.observability.CachePricingObserver cachePricingObserver,
                                     dev.pointsman.gateway.routing.RequirementsExtractor requirementsExtractor,
                                     io.micrometer.core.instrument.MeterRegistry meters,
                                     dev.pointsman.gateway.ratelimit.AffordabilityFilter affordabilityFilter,
                                     ObjectProvider<dev.pointsman.gateway.ratelimit.BudgetOracle> budgetOracle,
                                     ObjectProvider<dev.pointsman.gateway.redis.RedisScriptExecutor> redisExecutor,
                                     dev.pointsman.gateway.routing.ProviderHealthRegistry healthRegistry,
                                     // No literal default in these two placeholders on purpose:
                                     // the shipped default lives once, on the enum, and a blank
                                     // or absent property parses to it (Phase 1, one truth).
                                     @Value("${pointsman.resolution.unknown-model:}") String unknownModel,
                                     @Value("${pointsman.resolution.on-denied:}") String onDenied,
                                     @Value("${pointsman.ratelimit.budget.price-per-1k-tokens:0.0}") BigDecimal pricePer1kTokens,
                                     @Value("${pointsman.guardrails.expose-results-in-body:false}") boolean exposeGuardrailResultsInBody,
                                     @Value("${pointsman.streaming.assembly-max-chars:524288}") int streamAssemblyMaxChars,
                                     @Value("${pointsman.streaming.assembly-max-tool-calls:128}") int streamAssemblyMaxToolCalls,
                                     StreamSettlementExecutor streamSettlement) {
        if (streamAssemblyMaxChars < 1 || streamAssemblyMaxToolCalls < 1)
            throw new IllegalArgumentException("pointsman.streaming.assembly-max-chars and assembly-max-tool-calls must be positive");
        this.streamAssemblyMaxChars = streamAssemblyMaxChars;
        this.streamAssemblyMaxToolCalls = streamAssemblyMaxToolCalls;
        this.requestAdmission      = requestAdmission;
        this.router                = router;
        this.exceptionMapper       = exceptionMapper;
        this.modelResolver         = modelResolver;
        this.objectMapper          = objectMapper;
        this.auditLogger           = auditLogger;
        this.cacheService          = cacheService;
        this.streamReplayer        = streamReplayer;
        this.streamIdleTimeout     = streamIdleTimeout;
        this.guardrailService      = guardrailService;
        this.usageRecorder         = usageRecorder;
        this.streamingCacheEnabled = streamingCacheEnabled;
        this.exposeGuardrailResultsInBody = exposeGuardrailResultsInBody;
        this.rewardReporter        = rewardReporter.orElse(null);
        this.concurrencyDimension  = concurrencyDimension;
        this.limitRuleEngine       = limitRuleEngine;
        this.tokenEstimator        = tokenEstimator;
        this.admissionPolicy       = admissionPolicy;
        this.modelRegistry         = modelRegistry;
        this.tracing               = tracing;
        this.allowSetCalculator    = allowSetCalculator;
        this.allowSetShadow        = allowSetShadow;
        this.treeDecides           = treeDecides;
        this.cachePricingObserver  = cachePricingObserver;
        this.requirementsExtractor = requirementsExtractor;
        this.meters                = meters;
        this.streamSettlement = streamSettlement;
        // Registered at construction so the counter is exported (at zero) before any failure: a soak that saw no series
        // could not tell "never failed" from "never exported". The soak's stability gate refuses an absent counter.
        meters.counter("gateway.stream.settlement.failures");
        meters.counter("gateway.stream.cancel.contained");
        meters.counter("pointsman.learning.observer_failures", "observer", "cost");
        meters.counter("pointsman.learning.observer_failures", "observer", "direct");
        meters.counter("gateway.stream.truncated");
        this.affordabilityFilter   = affordabilityFilter;
        this.budgetOracle          = budgetOracle;
        this.redisExecutor         = redisExecutor;
        this.healthRegistry        = healthRegistry;
        this.globalUnknownModel    = ResolutionPolicy.UnknownModel.parse(unknownModel,
                ResolutionPolicy.UnknownModel.DEFAULT);
        this.globalOnDenied        = ResolutionPolicy.OnDenied.parse(onDenied,
                ResolutionPolicy.OnDenied.DEFAULT);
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
            @RequestHeader(value = "X-Include-Reasoning", required = false) String includeReasoningHeader,
            // The bandit sampling-key hint: overrides the regex TaskTypeClassifier so callers who
            // KNOW their workload (a bake-off, an eval harness, a task-labeled agent) can key
            // posteriors per task. CLOSED vocabulary, typos 400 (the X-Route-Mode contract).
            @RequestHeader(value = "X-Task-Type", required = false) String taskTypeHeader,
            // Slice ② (D-S9-1): the ladder directives. NOTE X-Route-Mode ≠ the pre-existing
            // X-Routing-Mode above (smart-routing tier override) — one character apart by ruling;
            // parsed independently, never conflated (V-14 hazard, pinned by test).
            // A SESSION LIMIT IS AN OPS CONTROL INSIDE A CREDENTIAL, NEVER A SECURITY BOUNDARY.
            // The session is caller-declared: this one header, mapped to the session attribute
            // at the decision. A caller can mint fresh identifiers at will, so the credential
            // remains the boundary - session rules exist for the caller's OWN runaway agents
            // and loops, not against adversaries; never treat a halt as containment. The
            // sub-agent contract is documentation, not mechanism: calls made on behalf of the
            // same task carry the same value, so a runaway agent tree halts as ONE session -
            // and a caller who mints fresh identifiers escapes the halt, which is the boundary
            // just stated rather than a defect to fix.
            @RequestHeader(value = "X-Session-Id", required = false) String sessionHeader,
            @RequestHeader(value = "X-Route-Mode", required = false) String routeModeHeader,
            @RequestHeader(value = "X-Route-Preference", required = false) String routePreferenceHeader,
            @RequestHeader Map<String, String> allHeaders,
            jakarta.servlet.http.HttpServletResponse servletResponse) {
        // ACCEPTED WORK, COUNTED (see StreamSettlementExecutor): the ticket is open until this request has settled -
        // on return for a synchronous call, at the stream's settlement for a provider stream - so a shutdown waits
        // for it instead of closing the stores under it.
        StreamSettlementExecutor.Ticket accepted = streamSettlement.accept();
        boolean returned = false;
        try {
            Object response = handleChatCompletions(request, cacheControlHeader, temperatureModeHeader, contextModeHeader,
                    guardrailsHeader, routingModeHeader, includeReasoningHeader, taskTypeHeader, sessionHeader,
                    routeModeHeader, routePreferenceHeader, allHeaders, servletResponse, accepted);
            returned = true;
            return response;
        } finally {
            // A stream that was handed off closes its ticket at settlement; anything else - a synchronous return,
            // a refusal, or an exception escaping even after the hand-off - closes it here (closing twice is safe).
            if (!returned || !accepted.handedToStream()) accepted.close();
        }
    }

    private Object handleChatCompletions(
            ChatCompletionRequest request,
            String cacheControlHeader,
            String temperatureModeHeader,
            String contextModeHeader,
            String guardrailsHeader,
            String routingModeHeader,
            String includeReasoningHeader,
            String taskTypeHeader,
            String sessionHeader,
            String routeModeHeader,
            String routePreferenceHeader,
            Map<String, String> allHeaders,
            jakarta.servlet.http.HttpServletResponse servletResponse,
            StreamSettlementExecutor.Ticket accepted) {

        // ── Stage 1: identity (the scope chain feeds A*) ──────────────────────────
        // ApiKeyAuthFilter authenticated this request (a real key's bundle, or the shared anonymous
        // identity when require-virtual-key=false). A null bundle (security-less test contexts)
        // gets the all-INHERIT chain: "no key" never means "no filter" (REQ-S3-12).
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        IdentityBundle bundle = auth instanceof ApiKeyAuthentication apiKeyAuth ? apiKeyAuth.identity() : null;
        String tenantId = cacheScope(bundle);   // C-1: anonymous scopes carry a per-request salt (no sharing)

        // X-Requested-Model rides EVERY response, success or error — set before any stage can
        // throw (the transparency contract's raw-input echo, §6).
        if (request.model() != null && !request.model().isBlank()) {
            servletResponse.setHeader("X-Requested-Model", request.model().strip());
        }

        // Slice ② (REQ-S9-08/09, V-14): the caller's route directives, parsed ONCE at intake —
        // header → per-key V12 column → global default; closed-enum typos 400 here.
        final RouteDirectives directives = RouteDirectives.parse(
                routeModeHeader, routePreferenceHeader, request.serviceTier(), bundle);
        if (directives.modeNonDefault()) {
            servletResponse.setHeader("X-Route-Mode", "consistency");   // echoed (REQ-S10-01)
        }
        if (directives.preferenceNonDefault()) {
            servletResponse.setHeader("X-Route-Preference",
                    directives.preference().name().toLowerCase(Locale.ROOT));
        }
        if (directives.modeNonDefault() || directives.preferenceNonDefault()) {
            io.micrometer.tracing.Span span = tracing.currentSpan();
            dev.pointsman.gateway.observability.GatewayTracing.tag(span,
                    "pointsman.route.mode", directives.mode().name().toLowerCase(Locale.ROOT));
            dev.pointsman.gateway.observability.GatewayTracing.tag(span,
                    "pointsman.route.preference", directives.preference().name().toLowerCase(Locale.ROOT));
        }

        // EVERY HEADER THAT CAN REFUSE IS PARSED HERE, BEFORE ADMISSION (September 2026 review,
        // G05; X-Guardrails, X-Cache-Control and X-Routing-Mode are parsed later and fall back on
        // unknown input rather than throwing, and they sit inside the guard). X-Task-Type
        // is validated at the door with the X-Route-Mode contract - an unknown value 400s with the
        // menu - and until this slice that parse sat AFTER admit() had acquired the concurrency
        // slot and opened the reservation, and BEFORE the try whose catch releases them: the 400
        // escaped the guard, the slot sat in the gauge until the ten-minute eviction and the
        // estimate stayed burned for the window, repeatable by any caller with a typo. The two
        // mode parsers return null on unknown input rather than throwing, but they are header
        // parsing and they live with their siblings, so a future contributor who makes one strict
        // cannot reopen the window. What the parses PRODUCE is consumed after admission, where it
        // always was (the MDC put rides to strategy-select unchanged).
        MessageRoles.validate(request);   // G07: an unknown role is a 400 here, never a demotion later
        RequestControls.validate(request); // G06: a recognised control is implemented or refused, never dropped
        final String taskTypeHint = dev.pointsman.gateway.routing.bandit.TaskTypeClassifier.parseHint(taskTypeHeader);
        final TemperatureMode tempMode = TemperatureMode.parse(temperatureModeHeader);
        final ContextMode ctxMode = ContextMode.parse(contextModeHeader);

        // ── ADMISSION (dev.pointsman.gateway.pipeline.RequestAdmission) ────────────────────
        // Scope path, A*, resolution, the reservation, the DEGRADE re-entry, the concurrency slot,
        // the throttle hold and the budget gate are ONE sequence, and it lives in one place so a
        // second endpoint can have it without copying it. requires(r) is extracted HERE because it
        // is derived from THIS endpoint's body; the seam takes the finished object, and the token
        // estimates for the same reason.
        // EXACT-TOKENIZER MODE counts the AUTHORISED ROUTE, not the raw name: an unknown or omitted name the
        // documented resolution policy serves (fallback-to-allowed, a key default) names no row to count with until
        // admission has resolved it. So the intake requirements carry no count, and admission resolves, counts that
        // route's encodings and hands back the counted requirements (RequestAdmission, the note above admit). Estimate
        // mode counts here, before admission, exactly as before.
        final boolean exactTokenizer = tokenEstimator.tokenizerMode();
        Requirements intake = exactTokenizer
                ? requirementsExtractor.extractUncounted(request)
                : requirementsExtractor.extract(request);
        long estOutput = tokenEstimator.outputEstimate(request);      // max_tokens (default 4096)
        // THE DEGRADE DISCLOSURE, rendered by this caller at the moment the seam decides it.
        // MANDATORY: a silent substitution is a lie about what served. It is a callback and not a
        // field on the result because a SECOND-HOP degrade substitutes and then refuses, and a
        // refusal leaves admission by throwing - so a header written from the returned value
        // would be missing on precisely the path that most needs it.
        final ChatCompletionRequest atIntake = request;   // effectively-final for the lambda
        // R2: the settlement value of a provider call that COMPLETED, captured before the output
        // stage runs, so a throw after the bill (an enforcing output guardrail is the designed
        // case, anything later the same) settles what was billed rather than refunding it. Null
        // until a provider call completes; a single-flight follower never sets it, because it
        // made no call. Declared here so the admission catch below can read it for EVERY throw.
        final java.util.concurrent.atomic.AtomicReference<ExecutionResult> billed =
                new java.util.concurrent.atomic.AtomicReference<>();
        final RoutingOutcome.Capture billedRouting = new RoutingOutcome.Capture();
        // N5: the failure-row hook (GatewayExceptionHandler) names the deployment a send last went to from this cell
        var captureAttrs = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (captureAttrs != null) {
            captureAttrs.setAttribute(RequestAdmission.CAPTURE_ATTRIBUTE, billedRouting,
                    org.springframework.web.context.request.RequestAttributes.SCOPE_REQUEST);
        }
        // V52: read on the request thread, carried explicitly to every writer from here.
        billedRouting.requestIdentity(dev.pointsman.gateway.tenancy.RequestIdentity.current());
        RequestAdmission.Admission admission = requestAdmission.admit(bundle, tenantId,
                request.model(), intake, intake.contextFloor(), estOutput, sessionHeader, routingModeHeader,
                request,   // the resolver's blank-model rungs read this; a null switches them off
                (from, to, hopSpent, substituted) -> {
                    servletResponse.setHeader("X-Degraded", from + "->" + to
                            + (hopSpent ? " refused: a second degrade crossed and the hop is spent" : ""));
                    emitDisclosure(servletResponse, atIntake.withModel(to), substituted, routingModeHeader);
                },
                exactTokenizer ? tokenEstimator.counting(request) : null);
        admission.requestIdentity(billedRouting.requestIdentity());
        // THE RESERVATION IS OPEN FROM HERE TO EVERY EXIT (review finding 8.3), AND "HERE" IS THE
        // LINE AFTER admit() RETURNS. The seam released what it acquired for a throw raised inside
        // admit; from here the refund is the caller's, through the SAME single implementation -
        // Admission.abandon(), idempotent by the engine's once-guard and the slot's. One
        // implementation, never one release per site: a site added later is covered by
        // construction. That sentence used to be true only from fifty-seven lines further down:
        // the disclosure, the audit line, the MDC puts, the remaining-limit headers and the
        // X-Task-Type parse all sat between the acquisition and this guard, and the parse threw
        // (September 2026 review, G05). Nothing sits between them now, so an Error or a header
        // write on a committed response in the moved region is covered by the same catch that
        // was written for them.
        try {
            // The count admission reserved with (the intake count in estimate mode): every later reader uses this one.
            final Requirements requirements = admission.requirements();
            billedRouting.admittedPromptTokens(requirements.contextFloor());
            billedRouting.admittedOutputTokens(estOutput);   // native usage trust: the floor of an untrusted usage
            RegistrySnapshot snapshot = admission.snapshot();
            EffectiveAllowSet allowSet = admission.allowSet();
            ResolutionOutcome outcome = admission.outcome();
            String routeKey = admission.routeKey();
            dev.pointsman.gateway.core.scope.ScopePath scopePath = admission.scopePath();
            dev.pointsman.gateway.ratelimit.LimitRuleEngine.Count ruleCount = admission.ruleCount();
            emitDisclosure(servletResponse, request, admission.resolvedOutcome(), routingModeHeader);
            // Boundary adapter (REQ-S3-10): downstream byte-consumers (cache keys, admission pricing,
            // provider bodies) read the OUTCOME-DERIVED name — the raw string lives only in
            // outcome.disclosure(); no later stage can re-read the original field.
            request = routeKey.equals(request.model()) ? request : request.withModel(routeKey);

            // The post-resolution route on the SERVER span — the trace twin of X-Resolved-Model.
            tracing.tagCurrent("pointsman.model.resolved", routeKey);
            tracing.tagCurrent("pointsman.allowset.size", Integer.toString(allowSet.size()));

            auditLogger.logRequest(request);

            if ("true".equalsIgnoreCase(includeReasoningHeader)) {
                // Reasoning pass-through opt-in (providers with the reasoningField quirk) — rides MDC
                // like PREFERRED_PROVIDER; RequestCorrelationFilter clears it with the rest.
                MDC.put(ModelRouter.INCLUDE_REASONING, "true");
            }

            // X-Session-Id also rides MDC to strategy-select, for session affinity: a declared session
            // IS the conversation, and it beats the body-derived identity because it stays stable
            // across an edited or branched history. Absent is the common case (the OpenAI wire has no
            // session concept), and affinity then identifies the conversation from the body instead.
            if (sessionHeader != null && !sessionHeader.isBlank()) {
                MDC.put(ModelRouter.SESSION_ID, sessionHeader);
            }

            // X-Task-Type, parsed before admission above, rides MDC to strategy-select like
            // INCLUDE_REASONING. Absent = the classifier decides, as today.
            if (taskTypeHint != null) {
                MDC.put(ModelRouter.TASK_TYPE, taskTypeHint);
            }

            // Emit remaining-quota headers SYNCHRONOUSLY now (reserve-time values), BEFORE any streaming
            // response commits and regardless of response path — so streaming / cache-hit / replay / sync
            // all carry them (avoids LiteLLM #27748, where a post-call hook dropped them on streaming).
            // The numbers are the rule counters' own; MAX (no rule spoke) is suppressed by the emitter.
            if (bundle != null) {
                emitRemainingHeaders(servletResponse, admission.rpmRemaining(), admission.tpmRemaining());
            }
            final PipelineContext pipeline = new PipelineContext(snapshot, allowSet, requirements,
                    outcome, admissionPolicy, tokenEstimator.defaultOutputTokens(), bundle);
            billedRouting.pricingSnapshot(snapshot);
            final BudgetGate budgetGate = admission.budgetGate();

            // Per-request guardrail skip list (X-Guardrails). resolveOverride gates it behind the operator
            // opt-out flag, so an untrusted caller can't bypass guardrails when it's not allowed.
            GuardrailOverride gOverride = guardrailService.resolveOverride(GuardrailOverride.parse(guardrailsHeader));

            // GR-2: the request-owned guardrail verdict accumulator (the RoutingOutcome.Capture pattern —
            // explicit, never a ThreadLocal). Filled by both chain walks; disclosed at every SUCCESS exit
            // as X-Guardrail-Result. Error exits disclose nothing extra: a block/fail-closed 4xx/503
            // envelope is already the loudest disclosure.
            final GuardrailOutcome gOutcome = new GuardrailOutcome();

            // INPUT guardrails (both streaming and non-streaming): may throw GuardrailViolationException
            // (→ OpenAI-shaped 400) or return a redacted request to proceed with. The credential's
            // scope path rides along - resolution walks it when present, by string when null.
            final ChatCompletionRequest req = guardrailService.applyInput(request, tenantId, scopePath, gOverride, gOutcome);
            // A quality-guarded group is served with the cache BYPASSED: a cached answer carries no policy or
            // evidence provenance, so replaying it would serve an answer the policy never vetted.
            CacheService.CacheControl cc = qualityServe != null && qualityServe.governs(req.model())
                    ? CacheService.CacheControl.NO_STORE : CacheService.CacheControl.parse(cacheControlHeader);
            // A cascade group releases only a verified answer: a stream or a tool call cannot wait for that, so either
            // is refused here, before any provider call (nothing billed; the admission catch refunds).
            if (qualityCascade != null) {
                qualityCascade.refuseUnsupported(req);
            }
            // Campaign 73 (Review 72 F1): the generation configuration this request's cached answers are identified by,
            // computed ONCE from the snapshot it was admitted under and handed unchanged to the lookup, the share and
            // the store - never recomputed from a registry that may change while the provider works.
            final dev.pointsman.gateway.registry.GenerationScope genScope = generationScopes != null ? generationScopes.of(req.model(), snapshot)
                    : dev.pointsman.gateway.registry.GenerationScope.of(snapshot, java.util.List.of(req.model()));

            // The request's routing↔reward correlation carrier: the router records the RoutingOutcome
            // at decision time; reward reporting reads decisionId/callStartMs off it after the response.
            // Explicit and request-owned — the replacement for BanditStrategy's ThreadLocal side-channel.
            final RoutingOutcome.Capture routing = billedRouting;

            if (req.isStreaming()) {
                log.debug("streaming request model={}", req.model());
                servletResponse.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache");
                servletResponse.setHeader("X-Accel-Buffering", "no");

                // A-G3: an enforcing OUTPUT guardrail that redacts/blocks can't run on a live stream — so
                // buffer the full (guarded) response and replay it as SSE instead of streaming live.
                if (guardrailService.requiresStreamBuffering(gOverride, tenantId, scopePath)) {
                    log.debug("enforcing output guardrail active → buffer-and-replay this stream");
                    Execution executed;
                    try {
                        executed = completeGuarded(req, tenantId, scopePath, cc, tempMode, ctxMode,
                                servletResponse, gOverride, allHeaders, routing, pipeline, directives, budgetGate,
                                gOutcome, billed, admission, genScope);
                    } catch (RuntimeException e) {
                        reportAttemptFailures(routing);   // REQ-S9-07: each FAILED arm, never a bystander
                        observeCost(routing, null, false, false);
                        throw e;                          // the admission catch settles a bill, else refunds
                    }
                    ChatCompletionResponse full = executed.response();
                    auditLogger.logResponse(req, full, 0);
                    reportAttemptFailures(routing);       // hops that failed before the serving arm
                    reportReward(routing.get(), full, executed.result().upstream(), bundle, routing.pricingSnapshot());
                    observeCost(routing, full, executed.result().upstream(), false);
                    decorateServe(servletResponse, routing, snapshot, full.model(), full, outcome, bundle);
                    // GR-2: buffered replay knows BOTH stages before the first byte — the header covers
                    // input AND output outcomes (the pin the live stream can't match).
                    emitGuardrailDisclosure(servletResponse, gOutcome);
                    // synchronous exit (buffered replay) → reconcile + release + record, from the value
                    admission.settle(executed.result(), routing.get(), elapsedSinceReceipt());
                    return streamReplayer.replay(full);
                }

                // GR-2, the LIVE-stream limit (structural at HEAD, documented not implicit): headers go out
                // before any output guarding could run — in fact OUTPUT rules don't run at all on a live
                // stream (only the enforcing-buffered path and the sync path call applyOutput). So the
                // header on these three exits carries INPUT-stage outcomes only.
                emitGuardrailDisclosure(servletResponse, gOutcome);
                // pointsman.cache.streaming.enabled gates the CACHE tee only: the lookup here and the
                // write-through on completion. The accounting tee (ledger row, counter reconcile,
                // budget reconcile, span cost, bandit reward) runs on every live stream regardless -
                // it used to ride the same null and, with the flag off, every streamed request was
                // refunded in full, ledgered nowhere and rewarded never (review finding 8.1).
                if (streamingCacheEnabled) {
                    CacheResult cached = replayable(cacheService.lookup(req, tenantId, cc, tempMode, ctxMode, genScope),
                            pipeline, req);
                    if (cached.hit()) {
                        // R8: secure the row's journal identity BEFORE announcing the hit (a refusal is a clean 503)
                        admission.secureLedgerIdentity(ExecutionResult.cache(cached.response().model(), cached.response().usage()));
                        setCacheHeaders(servletResponse, cached);
                        // G01's second defect: this replay ran with NO output guardrails. The cached
                        // copy was guarded when it was stored, but rules change; the sync hit path
                        // re-applies them and this one now does too, before the first byte.
                        ChatCompletionResponse guarded = guardrailService.applyOutput(
                                cached.response(), req, tenantId, scopePath, gOverride, gOutcome);
                        cacheService.promoteReplay(req, tenantId, cc, cached, guarded, genScope);
                        emitGuardrailDisclosure(servletResponse, gOutcome);
                        auditLogger.logResponse(req, guarded, 0);
                        // synchronous exit (cache hit) → reconcile + release + record (cost 0, no provider spend)
                        admission.settle(ExecutionResult.cache(guarded.model(), guarded.usage()),
                                null, elapsedSinceReceipt());
                        return streamReplayer.replay(guarded);
                    }
                    setCacheHeaders(servletResponse, cached);
                }
                return buildSseEmitter(req, streamingCacheEnabled ? tenantId : null, cc, tempMode, ctxMode,
                        admission.slot(), ruleCount, bundle, allHeaders, routing, pipeline, directives, budgetGate,
                        servletResponse, accepted, genScope);
            }

            log.debug("sync request model={}", req.model());
            long start = System.currentTimeMillis();
            Execution executed;
            try {
                executed = completeGuarded(req, tenantId, scopePath, cc, tempMode, ctxMode,
                        servletResponse, gOverride, allHeaders, routing, pipeline, directives, budgetGate,
                        gOutcome, billed, admission, genScope);
            } catch (RuntimeException e) {
                reportAttemptFailures(routing);   // REQ-S9-07: each FAILED arm, never a bystander
                observeCost(routing, null, false, false);
                throw e;                          // the admission catch settles a bill, else refunds
            }
            ChatCompletionResponse response = executed.response();
            // The bounded cascade (S7): the answer above is HELD - nothing has been written - until its verifier
            // accepts it or one operator-funded escalation is accepted instead. A refusal throws into the admission
            // catch, which settles the primary stage's bill: spent work stays accounted, nothing unverified escapes.
            reportAttemptFailures(routing);       // hops that failed before the serving arm
            dev.pointsman.gateway.quality.cascade.QualityCascade.Released cascaded = null;
            if (qualityCascade != null && qualityCascade.applies(req.model())) {
                cascaded = qualityCascade.run(req.model(), pipeline, req,
                        routing.routeConstraint() instanceof dev.pointsman.gateway.quality.routing.QualityRouteConstraint q ? q : null,
                        response, r -> guardrailService.applyOutput(r, req, tenantId, scopePath, gOverride, gOutcome));
                response = cascaded.response();
                servletResponse.setHeader("X-Quality-Cascade", cascaded.header());
            }
            long elapsed = System.currentTimeMillis() - start;
            auditLogger.logResponse(req, response, elapsed);
            // An escalated release means the primary arm's answer was REJECTED: reporting it as served would be a
            // hidden success assumption, so the decision teaches nothing.
            if (cascaded == null || !cascaded.escalated()) {
                reportReward(routing.get(), executed.response(), executed.result().upstream(), bundle,
                        routing.pricingSnapshot());
                observeCost(routing, executed.response(), executed.result().upstream(), false);
            } else {
                observeCost(routing, null, false, true);   // the verifier rejected the paid answer: no success
            }
            decorateServe(servletResponse, routing, snapshot, response.model(), response, outcome, bundle);
            // The synchronous SUCCESS exit, through the ONE settlement, from the ONE value: reconcile
            // to its truth, release the slot, write the ledger row at the same cost, tag the span.
            // Recorded whether or not rate limiting ran (Redis-off runs auth without it) — usage
            // accounting must not depend on the budget backend. The value carries the outbound key
            // that served (read off the per-request Capture at the call, never MDC) and whether
            // this request's call was its own, a cache hit, or a follower's share.
            admission.settle(executed.result(), routing.get(), elapsedSinceReceipt());
            // GR-2: disclose LAST — after audit/reward/accounting saw the un-augmented response, and
            // after the cache stored its copy (outcomes are per-request, never cached).
            emitGuardrailDisclosure(servletResponse, gOutcome);
            if (exposeGuardrailResultsInBody && !gOutcome.isEmpty()) {
                response = response.withGuardrailResults(gOutcome.view());   // opt-in body mirror (G-A)
            }
            return response;
        } catch (RuntimeException | Error e) {
            // R2 first, 8.3 second: if a provider call completed and billed before this throw,
            // settle that bill at the client's outcome; abandon() then finds the once-guarded
            // reconcile and the slot already done and refunds nothing. If nothing was billed,
            // abandon() is the whole story: the estimate comes back, the request burn stands.
            long surfacedAt = System.currentTimeMillis();
            settleWhatWasBilled(admission, billed, billedRouting, e);
            // Follow-up 3: a typed journal-admission refusal with no provider obligation (nothing upstream billed,
            // nothing settled) is a clean refusal; its optional failure row is skipped by the exception handler.
            // abandon() below still releases the reservations and the slot, exactly as before.
            ExecutionResult owed = billed.get();
            if (RequestAdmission.isCleanPreSendRefusal(e) && !admission.isSettled()   // fast-refusal (9 Nov): journal OR manifest refusal
                    && (owed == null || !owed.upstream())) {
                markCleanJournalRefusal(e);
            }
            long abandonStart = System.nanoTime();
            admission.abandon();
            if (refusalDiagnostics != null) {
                var attrs = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
                if (attrs != null && Boolean.TRUE.equals(attrs.getAttribute(RequestAdmission.CLEAN_JOURNAL_REFUSAL_ATTRIBUTE,
                        org.springframework.web.context.request.RequestAttributes.SCOPE_REQUEST))) {
                    Object reason = attrs.getAttribute(RequestAdmission.CLEAN_JOURNAL_REFUSAL_REASON_ATTRIBUTE,
                            org.springframework.web.context.request.RequestAttributes.SCOPE_REQUEST);
                    int status = e instanceof dev.pointsman.gateway.exception.GatewayException ge ? ge.getHttpStatus() : 500;
                    refusalDiagnostics.cleanRefusal(billedRouting.requestIdentity().requestId(), (String) reason, "sync", status);
                }
            }
            if (refusalDiagnostics != null) {   // diagnostic only (follow-up 2): where a journal refusal spends its time
                var attrs = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
                refusalDiagnostics.refusedInController(
                        attrs instanceof org.springframework.web.context.request.ServletRequestAttributes s ? s.getRequest() : null,
                        e, surfacedAt, System.nanoTime() - abandonStart);
            }
            throw e;
        }
    }

    /**
     * The S10 disclosure emission — one place, fed entirely by the {@link ResolutionOutcome}:
     * {@code X-Requested-Model} (the raw input, whenever one was supplied) and
     * {@code X-Model-Resolution} (the reason, whenever resolution was not a plain exact hit) are
     * ADDITIVE; {@code X-Resolved-Model} keeps emitting byte-identically to the pre-slice
     * controller for every pre-existing scenario shape (alias/prefix rewrites, blank→smart tiers,
     * blank→semantic groups — the pinned formats).
     */
    private void emitDisclosure(jakarta.servlet.http.HttpServletResponse response,
                                ChatCompletionRequest request, ResolutionOutcome outcome,
                                String routingModeHeader) {
        String requested = request.model() == null ? "" : request.model().strip();
        List<ResolutionOutcome.Reason> chain = outcome.disclosure().reasonChain();
        if (chain.isEmpty() || chain.equals(List.of(ResolutionOutcome.Reason.EXACT))
                || chain.equals(List.of(ResolutionOutcome.Reason.TIER))) {
            return;   // exact intent honored as-is: no rewrite to disclose
        }
        ResolutionOutcome.Reason first = chain.get(0);
        ResolutionOutcome.Reason last = chain.get(chain.size() - 1);

        // X-Model-Resolution: the spec's reason vocabulary (§6). REDIRECT emits the row-4 literal
        // in ASCII (header values must be ISO-8859-1-safe; the doc arrow is typography).
        String resolutionValue = switch (first) {
            case REDIRECT -> "retired->successor";
            case FALLBACK -> "fallback (unresolvable \"" + requested + "\")";
            default -> outcome.disclosure().reasonString();
        };
        response.setHeader("X-Model-Resolution", resolutionValue);

        // X-Resolved-Model: byte-compatible with the pre-slice emissions.
        String from = requested.isEmpty() ? "no model specified" : "\"" + requested + "\"";
        switch (last) {
            case ALIAS, PREFIX, NORMALIZED, REDIRECT, DEFAULT, FALLBACK, SUBSTITUTED -> {
                String resolved = outcome.disclosure().resolved();
                log.info("model resolved: {} → '{}' ({})", from, resolved, last);
                response.setHeader("X-Resolved-Model", resolved + " ("
                        + last.name().toLowerCase(Locale.ROOT) + " from " + from + ")");
            }
            case SMART -> {
                RoutingMode mode = RoutingMode.parse(routingModeHeader);
                if (mode == null) {
                    mode = RequestProfile.of(request).suggestedMode();   // deterministic recompute
                }
                String modeName = mode.name().toLowerCase(Locale.ROOT);
                MDC.put("pointsman-routing-mode", modeName);
                response.setHeader("X-Routing-Mode", modeName);
                response.setHeader("X-Resolved-Model",
                        outcome.disclosure().resolved() + " (smart:" + modeName + ")");
            }
            case SEMANTIC -> {
                String group = outcome.disclosure().resolved();
                response.setHeader("X-Resolved-Model", group + " (semantic)");
                response.setHeader("X-Semantic-Group", group);
                // The score is the operator's only evidence for tuning the semantic threshold;
                // it was computed and discarded here until 2026-09-01 while two documents
                // promised it. Rounded to 4 places - a similarity, not a secret.
                if (outcome instanceof ResolutionOutcome.RouteSet rs && rs.semanticScore() != null) {
                    response.setHeader("X-Semantic-Score",
                            String.format(java.util.Locale.ROOT, "%.4f", rs.semanticScore()));
                }
            }
            case EXACT, TIER -> { }
        }
    }


    /**
     * Cache lookup → provider compute, with OUTPUT guardrails applied <em>inside</em> the compute (so the
     * cached/stored copy is already guarded — audit A-G2) and re-applied on a cache hit (in case rules
     * changed since it was stored). Returns the final response; throws {@link
     * dev.pointsman.gateway.guardrail.GuardrailViolationException} if an enforcing output guardrail blocks.
     */
    /** What a completed request carries to its exit: the answer for the client and the settlement
     *  value for every consumer of what it cost. Shared whole through single-flight, so a follower
     *  receives the leader's value and labels its own row as a coalesced delivery. */
    private record Execution(ChatCompletionResponse response, ExecutionResult result) { }

    private Execution completeGuarded(ChatCompletionRequest req, String tenantId,
                                      dev.pointsman.gateway.core.scope.ScopePath scopePath,
                                      CacheService.CacheControl cc, TemperatureMode tempMode,
                                      ContextMode ctxMode,
                                      jakarta.servlet.http.HttpServletResponse servletResponse,
                                      GuardrailOverride gOverride,
                                      Map<String, String> requestHeaders,
                                      RoutingOutcome.Capture routing,
                                      PipelineContext pipeline,
                                      RouteDirectives directives,
                                      BudgetGate budgetGate,
                                      GuardrailOutcome gOutcome,
                                      java.util.concurrent.atomic.AtomicReference<ExecutionResult> billed,
                                      RequestAdmission.Admission admission, dev.pointsman.gateway.registry.GenerationScope genScope) {
        CacheResult cached = replayable(cacheService.lookup(req, tenantId, cc, tempMode, ctxMode, genScope),
                pipeline, req);
        if (cached.hit()) {
            // R8: secure the row's journal identity BEFORE announcing the hit (a refusal is a clean 503)
            admission.secureLedgerIdentity(ExecutionResult.cache(cached.response().model(), cached.response().usage()));
            setCacheHeaders(servletResponse, cached);
            ChatCompletionResponse guarded = guardrailService.applyOutput(
                    cached.response(), req, tenantId, scopePath, gOverride, gOutcome);
            cacheService.promoteReplay(req, tenantId, cc, cached, guarded, genScope);
            return new Execution(guarded, ExecutionResult.cache(guarded.model(), guarded.usage()));
        }
        setCacheHeaders(servletResponse, cached);
        // Under single-flight coalescing only the LEADER runs this supplier — followers share the
        // leader's Execution and their capture stays empty (no decision was made for them, so no
        // reward), the same semantics the ThreadLocal had, now by explicit construction. (The GR-2
        // outcome is the leader's own; a follower's accumulator honestly reflects only ITS input walk.)
        java.util.function.Supplier<Execution> ownCall = () -> {
                    ChatCompletionResponse raw = router.complete(req, requestHeaders, routing, pipeline,
                            directives, budgetGate);
                    // THE VALUE IS BUILT HERE, before the output stage sees the answer: the provider
                    // has billed, and whatever applyOutput decides, that bill is what settles.
                    // AO-R2 / N1: the ledger books the floored usage; the client (and the output guardrails) keep the
                    // provider's reinterpreted usage with its markers - the same split as the stream path.
                    dev.pointsman.gateway.api.dto.Usage booked = bookedUsage(raw.usage(), routing, raw.model());
                    ExecutionResult upstream = ExecutionResult.upstream(raw.model(), routing.servedProvider(),
                            routing.servedProviderCredential(), routing.physicalAttemptId(), booked,
                            requestAdmission.costOf(pipeline.snapshot(), raw.model(), booked));
                    billed.set(upstream);
                    ChatCompletionResponse guarded = guardrailService.applyOutput(
                            raw, req, tenantId, scopePath, gOverride, gOutcome);
                    return new Execution(guarded, upstream);
                };
        dev.pointsman.gateway.cache.SingleFlight.Shared<Execution> shared = cacheService.computeWithSingleFlight(
                req, tenantId, cc, tempMode, ctxMode, ownCall, Execution::response, genScope);
        if (shared.coalesced()) {
            // G03, the sharing half: execution sharing keys on the same composite key as exact
            // replay, and that key describes the REQUEST TEXT, not the caller. Before the leader's
            // answer is handed over, this follower proves it may use the served model and that the
            // answer fits its own output cap; otherwise it computes on its own behalf (and pays its
            // own way: an UPSTREAM result of its own), rather than receiving an answer that
            // violates the request it made. Chosen over widening the single-flight key because
            // the servable rule is finish-reason-aware and cannot be expressed as key equality.
            if (!dev.pointsman.gateway.cache.CacheReplayPolicy.shareable(
                    pipeline.allowSet(), shared.value().response(), replayCap(req, pipeline, shared.value().response().model()))) {
                meters.counter("gateway.cache.share_refused", "reason", "allow_set").increment();
                return ownCall.get();
            }
            // R1: a follower's row is a delivery against the leader's attempt, never a call of its own.
            ExecutionResult delivery = shared.value().result().asCoalesced();
            billed.set(delivery);
            ChatCompletionResponse guarded = guardrailService.applyOutput(shared.value().response(),
                    req, tenantId, scopePath, gOverride, gOutcome);
            return new Execution(guarded, delivery);
        }
        return shared.value();
    }

    /**
     * G01: a cache hit is served only when THIS caller may use the model in the cached body; an
     * entry written for a caller with a wider allow set (a group route, or a fallback-served
     * entry under a concrete model's key) is a MISS for this one, disclosed as such on
     * {@code X-Cache-Semantic}, and the request routes normally. The exact and semantic tiers
     * both pass through here; single-flight followers have their own check above.
     */
    private Integer replayCap(ChatCompletionRequest request, PipelineContext pipeline, String servedModel) {
        if (request.maxTokens() != null) return request.maxTokens();
        var row = pipeline.snapshot().entry(servedModel);
        return dev.pointsman.gateway.routing.ContextFit.outputCap(null, pipeline.assumedOutputTokens(),
                pipeline.requirements().contextFloor(), row == null ? null : row.contextWindow(),
                row == null ? null : row.maxOutput());
    }

    private CacheResult replayable(CacheResult cached, PipelineContext pipeline, ChatCompletionRequest request) {
        if (!cached.hit()) {
            return cached;
        }
        if (dev.pointsman.gateway.cache.CacheReplayPolicy.shareable(pipeline.allowSet(), cached.response(), replayCap(request, pipeline, cached.response().model()))) {
            return cached;
        }
        meters.counter("gateway.cache.replay_refused").increment();
        log.debug("cache hit refused: served model {} is outside this caller's allow set", cached.response().model());
        return CacheResult.miss(CacheResult.SemanticOutcome.REPLAY_REFUSED);
    }

    /**
     * R2: the provider was paid before something after the call threw - an enforcing output
     * guardrail is the designed case, any later failure the same. Settle what was billed at the
     * client's outcome, and mark the request so the exception handler's failure-row hook does not
     * add a zero row on top. The admission catch's {@code abandon()} that follows finds the
     * once-guarded reconcile and the released slot already done.
     */
    private void settleWhatWasBilled(RequestAdmission.Admission admission,
                                     java.util.concurrent.atomic.AtomicReference<ExecutionResult> billed,
                                     RoutingOutcome.Capture routing, Throwable cause) {
        ExecutionResult result = billed.get();
        if (result == null || admission.isSettled()) {
            return;   // nothing reached a provider, a follower shared a leader's answer, or the
                      // success exit already settled and something threw after it: abandon() is right
        }
        if (!result.upstream() && RequestAdmission.isCleanPreSendRefusal(cause)) {   // fast-refusal (9 Nov)
            // Follow-up 3: an unsettled delivery (a coalesced follower, a cache hit) whose journal identity was just
            // REFUSED at admission. settleBilled() would only ask the journal again to record the error - and, if a place
            // had freed, wait on the saturated journal with the client's response held. Nothing of its own was billed
            // (a delivery shares the leader's charge), so return through abandon()'s release instead.
            markCleanJournalRefusal(cause);
            return;
        }
        int status = 500;
        String errorType = "internal_error";
        if (cause instanceof dev.pointsman.gateway.exception.GatewayException ge) {
            status = ge.getHttpStatus();
            errorType = ge.getCode() != null ? ge.getCode() : ge.getErrorType();
        }
        try {
            admission.settleBilled(result, routing.get(), status, errorType, elapsedSinceReceipt());
        } catch (dev.pointsman.gateway.tenancy.UsageJournal.JournalUnavailableException unavailable) {
            // R8: refused before anything settled (a delivery's identity could not be secured): the caller's
            // abandon() releases the reservation. Settled and THEN failed to record: as before, it propagates.
            if (admission.isSettled()) throw unavailable;
            // Follow-up 3: the client keeps its own outcome (an output-policy 400 stays a 400), and the precise fact -
            // this request's delivery was refused at journal admission - reaches the failure-row hook, which then does
            // not ask the journal a third time. Only for a delivery: an upstream result's identity already exists.
            if (unavailable.admissionRefused() && !result.upstream()) markCleanJournalRefusal(unavailable);
            return;
        }
        var attrs = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            attrs.setAttribute(RequestAdmission.SETTLED_ATTRIBUTE, Boolean.TRUE,
                    org.springframework.web.context.request.RequestAttributes.SCOPE_REQUEST);
        }
    }

    /** Follow-up 3: marks the current request as a clean journal-admission refusal (see
     *  {@link RequestAdmission#CLEAN_JOURNAL_REFUSAL_ATTRIBUTE}). Request thread only; a no-op outside a request. */
    private static void markCleanJournalRefusal(Throwable refusal) {
        var attrs = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            attrs.setAttribute(RequestAdmission.CLEAN_JOURNAL_REFUSAL_ATTRIBUTE, Boolean.TRUE,
                    org.springframework.web.context.request.RequestAttributes.SCOPE_REQUEST);
            attrs.setAttribute(RequestAdmission.CLEAN_JOURNAL_REFUSAL_REASON_ATTRIBUTE,
                    RequestAdmission.cleanPreSendRefusalReason(refusal),
                    org.springframework.web.context.request.RequestAttributes.SCOPE_REQUEST);
        }
    }

    /** GR-2: the {@code X-Guardrail-Result} write — ABSENT when the chain was clean (silence = clean,
     *  Ruling G-A), a compact names-and-counts summary otherwise. Called only at success exits. */
    private static void emitGuardrailDisclosure(jakarta.servlet.http.HttpServletResponse response,
                                                GuardrailOutcome outcome) {
        String value = outcome.headerValue();
        if (value != null) {
            response.setHeader("X-Guardrail-Result", value);
        }
    }



    private static void setCacheHeaders(jakarta.servlet.http.HttpServletResponse servletResponse, CacheResult cached) {
        servletResponse.setHeader("X-Cache", cached.source());
        // Always-on self-description (fix 2 of the 128-token bug): a subsystem whose failure mode
        // is a confident wrong answer owes callers enough on the wire to spot it - and a caller
        // whose long request BYPASSED the semantic tier (skipped-window) can tell that from an
        // ordinary consulted miss, so falling hit rates on long traffic explain themselves.
        servletResponse.setHeader("X-Cache-Semantic", cached.semantic().token());
        if (!Double.isNaN(cached.threshold())) {
            servletResponse.setHeader("X-Cache-Threshold",
                    String.format(Locale.ROOT, "%.2f", cached.threshold()));
        }
        if ("HIT-L2".equals(cached.source())) {
            servletResponse.setHeader("X-Cache-Similarity",
                    String.format(Locale.ROOT, "%.4f", cached.similarity()));
        }
    }

    /**
     * Fires an async bandit reward update.  No-op when: bandit is disabled (rewardReporter null),
     * no bandit decision was made (decisionId null), or the response was a cache hit (the bandit
     * never selected a provider for a cache hit, so startMs would be null too).
     */
    /**
     * REQ-S10-01 — the serve-side decoration seam (ONE place, both sync and SSE paths):
     * X-Served-Provider (from the serving arm), and when the ladder walked: X-Attempted-Models +
     * the fallback disclosure vocabulary on X-Model-Resolution
     * ({@code fallback(<from> -> <served>, rung <n>, <error-type>)}). RFC 9745/8594 deprecation
     * headers ride the same seam (REQ-S10-03).
     */
    private void decorateServe(jakarta.servlet.http.HttpServletResponse resp,
                               RoutingOutcome.Capture routing, RegistrySnapshot snapshot,
                               String servedModel, ResolutionOutcome outcome, IdentityBundle bundle) {
        decorateServe(resp, routing, snapshot, servedModel, null, outcome, bundle);
    }

    private void decorateServe(jakarta.servlet.http.HttpServletResponse resp,
                               RoutingOutcome.Capture routing, RegistrySnapshot snapshot,
                               String servedModel, ChatCompletionResponse response,
                               ResolutionOutcome outcome, IdentityBundle bundle) {
        // Aliasing disclosure (ruled header-not-body): the provider's OWN model claim, from ITS
        // response, on every provider-served sync response - ALWAYS present when known, even
        // when identical to the request, because absence is ambiguous (older gateway, cache
        // hit, streamed response, error path) and absence-as-agreement would be a false signal.
        // Streams stay undisclosed, plainly: the concrete model arrives in the first chunk,
        // chunk mapping rewrites it request-side, and there is no honest header value before
        // the provider has spoken.
        if (response != null && response.providerModel() != null) {
            // PF-AO-1: provider text, so sanitized and bounded like every other surface that shows it
            resp.setHeader("X-Provider-Model", dev.pointsman.gateway.proxy.NativeUsageCapture.sanitizeModelId(response.providerModel()));
        }
        // Campaign 73: the generation setting the serving attempt was bound to (the admitted snapshot's row - an attempt
        // whose live row differed was refused before sending), present only when the serving row declares one.
        if (snapshot != null && servedModel != null) {
            String generation = dev.pointsman.gateway.registry.GenerationControls.cacheIdentity(snapshot.entry(servedModel));
            if (!generation.isEmpty()) {
                resp.setHeader("X-Served-Generation", generation);
            }
        }
        RoutingOutcome served = routing == null ? null : routing.get();
        if (served != null && served.armId() != null) {
            int cut = served.armId().indexOf(':');
            resp.setHeader("X-Served-Provider",
                    cut > 0 ? served.armId().substring(0, cut) : served.armId());
        }
        // The feedback correlation surface: a caller rating THIS response needs THIS response's
        // decision id, structurally - not the newest row of an async feed, which is a race (the
        // decision log only ever offers to a bounded queue; there is no happens-before between
        // this response and the row's visibility). Present only when a bandit decision exists,
        // same condition as the reward path itself.
        if (served != null && served.decisionId() != null) {
            resp.setHeader("X-Decision-Id", served.decisionId());
            // M-2, the multi-instance half of the same surface: the id alone only correlates on the
            // instance that decided, because the memo behind it is in-process - behind a balancer a
            // rating reaches that instance with probability 1/N and was otherwise dropped. The
            // receipt is the same decision, SIGNED (never encrypted), so any instance can attribute
            // the rating without shared state. Written HERE, where the served arm is already final
            // on both paths, so a rating can never reward the arm that was merely picked (8.2).
            if (rewardReporter != null && bundle != null) {
                rewardReporter.sealDecision(served, bundle.keyId())
                        .ifPresent(receipt -> resp.setHeader("X-Decision-Receipt", receipt));
            }
        }
        dev.pointsman.gateway.routing.FallbackLadder.LadderState ladder =
                routing == null ? null : routing.ladder();
        if (ladder != null && ladder.laddered()) {
            resp.setHeader("X-Attempted-Models", String.join(",", ladder.attemptedModels()));
            resp.setHeader("X-Model-Resolution", "fallback(" + ladder.primary().model() + " -> "
                    + servedModel + ", rung " + ladder.lastRung() + ", "
                    + ladder.lastErrorLabel() + ")");
        } else {
            // THE PRE-ATTEMPT SUBSTITUTION, disclosed. A concrete-model request whose only
            // deployment the health filter dropped BEFORE any attempt (breaker open, every
            // key cooling) is served by the next candidate in its route set - a provider
            // fallback - with no ladder walk, so the fallback vocabulary above never fired and
            // the caller saw a different provider answer with nothing on the response saying
            // why. Observed live with an open breaker: the observability half of the finding
            // the breaker-and-cooldown slice left open. The same vocabulary, one word for the
            // rung ("pre-attempt") and one for the reason ("unavailable"). RULED at the
            // information boundary: the caller learns that the model they asked for was
            // excluded and what served instead - their own request's outcome - and NOT whether
            // it was a breaker or a cooldown, because that is other callers' traffic (the
            // tenant-subtree precedent: nothing on the wire describes what is not yours). A
            // consistency-mode request never reaches here: the pinned model is exempt from
            // health dropping and refuses instead of substituting.
            String pinned = outcome instanceof ResolutionOutcome.Target(String modelId, var r, var d)
                    ? modelId : null;
            if (pinned != null && servedModel != null && !pinned.equals(servedModel)) {
                resp.setHeader("X-Model-Resolution",
                        "fallback(" + pinned + " -> " + servedModel + ", pre-attempt, unavailable)");
                meters.counter("pointsman.fallback.pre_attempt", "from", pinned, "to", servedModel)
                        .increment();
            }
        }
        if (qualityServe != null) {
            qualityServe.disclose(resp, routing, servedModel, bundle, snapshot, response);
        }
        // REQ-S10-06: span-level fallback trail (deliberately NO new ledger columns this slice).
        if (ladder != null) {
            io.micrometer.tracing.Span span = tracing.currentSpan();
            dev.pointsman.gateway.observability.GatewayTracing.tag(span,
                    "pointsman.fallback.attempts", Integer.toString(ladder.attempts()));
            if (ladder.laddered()) {
                dev.pointsman.gateway.observability.GatewayTracing.tag(span,
                        "pointsman.fallback.path", ladder.rungPath());
            }
        }
        DeprecationHeaders.apply(resp, snapshot, servedModel);
    }

    /** REQ-S9-07: every arm that FAILED on this request's ladder walk gets the error penalty —
     *  and ONLY those arms (a bystander decision arm that never dispatched learns nothing; a
     *  caller error was never recorded as a failed attempt). The serving arm's reward rides
     *  {@code reportReward} separately. */
    private void reportAttemptFailures(RoutingOutcome.Capture routing) {
        if (rewardReporter == null || routing == null) {
            return;
        }
        for (RoutingOutcome failed : routing.failedAttempts()) {
            rewardReporter.reportFailure(failed);
        }
    }

    /** Contained observer failures, for the rate-limited WARN (the counter carries every one). */
    private final java.util.concurrent.atomic.AtomicLong observerFailures = new java.util.concurrent.atomic.AtomicLong();

    /**
     * The request's terminal learning observation (cost sampler or direct learning), CONTAINED (review 17 Oct 2026, R3):
     * learning is never a reason to fail a request. A {@link RuntimeException} from an observer is counted as
     * {@code pointsman.learning.observer_failures{observer}} and logged (the first, then every thousandth), and the
     * request continues to its answer and its one settlement exactly as if the observer had succeeded. An
     * {@link Error} is not caught.
     */
    private void observeCost(RoutingOutcome.Capture routing, ChatCompletionResponse response, boolean servedUpstream,
                             boolean servedArmFailed) {
        try {
            observeCostUnguarded(routing, response, servedUpstream, servedArmFailed);
        } catch (RuntimeException e) {
            String observer = routing != null
                    && routing.routeConstraint() instanceof dev.pointsman.gateway.routing.bandit.DirectObservationScope
                    ? "direct" : "cost";
            meters.counter("pointsman.learning.observer_failures", "observer", observer).increment();
            long n = observerFailures.incrementAndGet();
            if (n == 1 || n % 1000 == 0) {
                log.warn("[learning] the {} observer failed and was contained; the request was answered and settled "
                        + "normally, but this observation was not learned ({} contained so far): {}",
                        observer, n, e.toString());
            }
        }
    }

    /**
     * {@code selection: cost} and {@code objective: cost}: teach the cost sampler what this request's attempts did -
     * every member ARM that failed before the serving one, the serving arm's realised cost (cache-aware registry price
     * of the usage the provider reported) when it served, or its failure when it broke mid-serve. Called exactly once
     * per request, at the request's terminal exit.
     *
     * <p>Arms are resolved structurally (review 17 Oct 2026, F2): a quality profile observes the arms the router noted
     * whose model is in the request's qualified set or baseline chain; a cost group observes only its own member arms.
     * Prices are the request's ADMITTED registry snapshot (R1), the one its choice was priced with, so a registry change
     * while the request was in flight does not re-normalise its usage with newer metadata.
     */
    private void observeCostUnguarded(RoutingOutcome.Capture routing, ChatCompletionResponse response,
                                      boolean servedUpstream, boolean servedArmFailed) {
        // learn-from-direct: observe - a request routed to one concrete model teaches the bandit groups containing it.
        // First, and independent of the cost sampler: a balanced group learns through the policy service.
        if (routing != null
                && routing.routeConstraint() instanceof dev.pointsman.gateway.routing.bandit.DirectObservationScope d) {
            var direct = directLearning;
            if (direct != null) {
                direct.observe(d, routing, response, servedUpstream, servedArmFailed);
            }
            return;
        }
        var cs = qualityCostSelector;
        if (cs == null || routing == null) {
            return;
        }
        // Two kinds of cost scope share the sampler: a quality profile with selection: cost (observed arms = those of
        // the qualified set plus the declared baseline chain it may also choose), and a bandit group with
        // objective: cost (observed arms = the group members the choice was made among).
        String scope;
        java.util.function.Function<String, dev.pointsman.gateway.routing.strategy.RouteCandidate> member;
        java.util.List<dev.pointsman.gateway.routing.strategy.RouteCandidate> group;
        if (routing.routeConstraint() instanceof dev.pointsman.gateway.quality.routing.QualityRouteConstraint q
                && q.costSelection() && q.refusal() == null) {
            scope = dev.pointsman.gateway.quality.routing.QualityCostSelector.key(q.orgId(), q.profileId());
            java.util.Set<String> models = new java.util.HashSet<>(q.qualified());
            models.addAll(q.baselineChain());
            member = id -> {
                var arm = routing.arm(id);
                return arm != null && models.contains(arm.model()) ? arm : null;
            };
            group = routing.notedArms().stream().filter(a -> models.contains(a.model())).toList();
        } else if (routing.routeConstraint() instanceof dev.pointsman.gateway.routing.bandit.CostObjectiveScope s) {
            scope = s.scope();
            member = s::member;
            group = s.candidates();
        } else {
            return;
        }
        for (RoutingOutcome failed : routing.failedAttempts()) {
            var arm = member.apply(failed.armId());
            if (arm != null) {
                cs.failedIn(scope, group, arm);
            }
        }
        RoutingOutcome served = routing.get();
        var arm = served == null ? null : member.apply(served.armId());
        if (arm == null) {
            return;
        }
        if (servedArmFailed) {
            cs.failedIn(scope, group, arm);
        } else if (servedUpstream && response != null) {
            // usage may be absent (a stream from a row without the streamUsage quirk): the sampler then records the
            // completion only, so a stream's failures are never counted without its successes
            int tokens = served.decisionContext() == null ? 1
                    : (int) Math.max(1, Math.round(Math.exp(served.decisionContext().logPromptLength())));
            var admitted = routing.pricingSnapshot();
            cs.servedIn(scope, group, arm, response.usage(), admitted != null ? admitted : modelRegistry.snapshot(),
                    tokens);
        }
    }

    /** R3 error_penalty: report the FLOOR reward for a failed request's bandit decision. */
    private void reportFailureReward(RoutingOutcome outcome) {
        if (rewardReporter != null && outcome != null) {
            rewardReporter.reportFailure(outcome);
        }
    }

    private void reportReward(RoutingOutcome outcome, ChatCompletionResponse response, boolean servedUpstream,
                              IdentityBundle bundle, dev.pointsman.gateway.registry.RegistrySnapshot admitted) {
        if (outcome == null) {
            return;
        }
        reportReward(outcome, System.currentTimeMillis() - outcome.callStartMs(), response, servedUpstream, bundle,
                admitted);
    }

    /**
     * Overload that accepts a pre-computed latency (streaming path where elapsed is already known).
     */
    private void reportReward(RoutingOutcome outcome, long latencyMs, ChatCompletionResponse response,
                              boolean servedUpstream, IdentityBundle bundle,
                              dev.pointsman.gateway.registry.RegistrySnapshot admitted) {
        // Only this request's OWN provider call teaches the learner: a cache hit and a coalesced
        // share made no decision, and the flag comes off the settlement value, never a header.
        if (rewardReporter == null || outcome == null || outcome.decisionId() == null
                || !servedUpstream || response == null) {
            return;
        }
        // NEW-1: the OWNER of this decision is the key that made the request (null for anonymous) —
        // stored so late feedback can be verified against the submitter.
        java.util.UUID ownerKeyId = bundle == null ? null : bundle.keyId();
        // A3: priced with the request's ADMITTED snapshot, frozen before the reward is queued
        rewardReporter.reportAsync(outcome, latencyMs, response.model(), response.usage(),
                (response.choices() != null && !response.choices().isEmpty())
                        ? response.choices().get(0).finishReason()
                        : null,
                ownerKeyId, admitted);
    }

    // ── New rate-limit path helpers (active only when ApiKeyAuthentication is present) ──────────────




    /**
     * The streaming half of the outbound tally (the sync half is in {@code ModelRouter}'s attempt,
     * beside the provider call). Two sites, and they are not arbitrary: the sync path has the usage
     * the instant the call returns, while a stream's usage does not exist until this completion, so
     * this is the same seam B-3 already uses to defer the serving attempt's budget reconcile. If
     * either site moves, the other is its twin.
     *
     * <p>BOTH KEYS, always. The tally is written under the provider name AND the credential member
     * id because they are two different facts: the provider total is what {@code isAvailable} and
     * the usage strategy read, and the member tally is what a key's own ceiling is measured
     * against. Recording only the provider here would leave every per-member ceiling as blind to
     * streams as the whole thing used to be.
     *
     * <p>A FAILED OR ABORTED STREAM STILL PAID. {@code doFinally} fires on error and cancel as well
     * as completion, and a stream that delivered two hundred tokens before it broke consumed two
     * hundred tokens of the vendor's quota. When the provider sent no usage block - which is the
     * usual case on an abort - this falls back to the same estimate the budget reconcile directly
     * above it uses, so a truncated stream is never free here either. A stream that produced
     * nothing at all records nothing: no bytes crossed, and the ladder's pre-first-byte path
     * already accounted for the attempt.
     *
     * <p>A cache hit never reaches this method: the replay path returns from
     * {@code streamReplayer.replay} without building this emitter, and a served hit consumes no
     * vendor quota, so there is nothing to tally.
     */
    void recordOutboundForStream(RoutingOutcome.Capture routing,
                                         ChatCompletionResponse assembled,
                                         ChatCompletionRequest request,
                                         dev.pointsman.gateway.streaming.StreamAccumulator accumulator,
                                         long unsettledPromptTokens) {
        RoutingOutcome served = routing == null ? null : routing.get();
        if (served == null || served.armId() == null) {
            return;   // nothing served: no vendor call to attribute
        }
        int promptTokens;
        int completionTokens;
        if (assembled != null && assembled.usage() != null) {
            dev.pointsman.gateway.api.dto.Usage booked = bookedUsage(assembled.usage(), routing, assembled.model());   // the same booking as the ledger
            promptTokens = booked.promptTokens();
            completionTokens = booked.completionTokens();
        } else if (accumulator.hasContent()) {
            // The abort case, charged the way the budget charges it: chars/4 rather than free.
            promptTokens = (int) admittedPrompt(request, routing);
            completionTokens = (int) accumulator.estimatedCompletionTokens();
        } else if (unsettledPromptTokens > 0) {
            // Settlement was impossible and the tenant is being charged the prompt estimate, so the
            // vendor ceiling must see the same number. Leaving it out here would have re-created
            // the defect one layer down: the tenant charged for quota the TPM ceiling never counted.
            promptTokens = (int) unsettledPromptTokens;
            completionTokens = 0;
        } else {
            return;   // no chunks and no usage: nothing crossed the wire
        }
        // The arm is "provider:model"; the tally wants the provider. Read off the CAPTURE, which
        // carries the arm that actually served after any pre-first-byte hop (8.2), never the pick.
        int cut = served.armId().indexOf(':');
        String providerName = cut > 0 ? served.armId().substring(0, cut) : served.armId();
        java.util.UUID member = routing.servedProviderCredential();
        healthRegistry.recordOutbound(providerName, member == null ? null : member.toString(),
                promptTokens, completionTokens);
    }


    /** Phase A: the ledger's uniform latency - receipt (correlation-filter stamp) to now.
     *  Request-thread only: the ThreadLocal is empty on Reactor threads. */
    private Long elapsedSinceReceipt() {
        Long start = receiptStartMs();
        return start == null ? null : System.currentTimeMillis() - start;
    }

    /** The error grammar a stream's failure row carries - the envelope code, else the type. */
    private String streamErrorType(Throwable failure, ChatCompletionRequest request) {
        if (failure == null) {
            return "stream_error";
        }
        dev.pointsman.gateway.exception.GatewayException typed =
                failure instanceof dev.pointsman.gateway.exception.GatewayException ge
                        ? ge : exceptionMapper.map("gateway", request.model(), failure);
        return typed.getCode() != null ? typed.getCode() : typed.getErrorType();
    }

    /** The correlation filter's receipt stamp, readable only on the request thread. */
    private static Long receiptStartMs() {
        var attrs = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        if (attrs instanceof org.springframework.web.context.request.ServletRequestAttributes servlet
                && servlet.getRequest().getAttribute(
                        dev.pointsman.gateway.observability.RequestCorrelationFilter.REQUEST_START_MS)
                        instanceof Long start) {
            return start;
        }
        return null;
    }

    /**
     * O-5 golden $ signals — emitted on the REQUEST thread (the server span is current, so these
     * counters carry an exemplar linking the spike to a trace). Bounded labels ONLY: {@code model} +
     * {@code provider} (both on the CardinalityGate allow-list) — never tenant/key/user; per-tenant cost
     * stays on the span ({@code pointsman.cost.usd} + {@code pointsman.tenant}), where cardinality is unbounded.
     *
     * <p>A served request records its spend ({@code gateway.request.cost.usd}); a cache hit records the
     * AVOIDED provider spend — the "does the cache pay for itself?" number ({@code
     * gateway.cache.cost_saved.usd} = what these tokens WOULD have cost at the served model's price).
     * Both guard {@code > 0} so unpriced models create no zero series.
     */
    private void recordGoldenSpend(RoutingOutcome servingOutcome, ChatCompletionResponse response,
                                   BigDecimal cost, boolean cacheHit) {
        if (response == null || response.model() == null) {
            return;
        }
        String model = response.model();
        if (cacheHit) {
            BigDecimal saved = costOf(response);   // the provider call the hit avoided
            if (saved.signum() > 0) {
                meters.counter("gateway.cache.cost_saved.usd", "model", model)
                        .increment(saved.doubleValue());
            }
            return;
        }
        if (cost != null && cost.signum() > 0) {
            meters.counter("gateway.request.cost.usd", "model", model,
                            "provider", providerLabel(servingOutcome))
                    .increment(cost.doubleValue());
        }
    }

    /** The serving provider from the arm id ({@code provider:model}); {@code unknown} when absent. Bounded
     *  by the provider set — a legal metric label (unlike the model-only cache-hit path). */
    private static String providerLabel(RoutingOutcome outcome) {
        if (outcome == null || outcome.armId() == null) {
            return "unknown";
        }
        int cut = outcome.armId().indexOf(':');
        return cut > 0 ? outcome.armId().substring(0, cut) : outcome.armId();
    }

    /** Server-span enrichment at the reconcile point: the provider that ACTUALLY answered (the served
     *  arm, after any chain advance) and the request's cost — the SAME BigDecimal the counter and
     *  ledger use, passed never recomputed, so trace, counter, and ledger agree by construction. */
    private static void tagServing(io.micrometer.tracing.Span serverSpan,
                                   RoutingOutcome outcome, BigDecimal cost) {
        if (outcome != null && outcome.armId() != null) {
            int cut = outcome.armId().indexOf(':');
            dev.pointsman.gateway.observability.GatewayTracing.tag(serverSpan, "pointsman.provider.selected",
                    cut > 0 ? outcome.armId().substring(0, cut) : outcome.armId());
        }
        dev.pointsman.gateway.observability.GatewayTracing.tag(serverSpan, "pointsman.cost.usd",
                cost == null ? "0" : cost.toPlainString());
    }

    /**
     * The streaming settlement value: OBSERVED when the provider's usage chunk arrived, ESTIMATED
     * (prompt from the request, output from what streamed including tool-call arguments) when it
     * did not. Built once per stream, on completion or on the partial-stream exit, and read by
     * every consumer. The attempt id is minted here because a stream's attempt completes here.
     */
    /**
     * PF-AO-2: the terminal outcome of a stream for its usage row, or null for a stream that completed: a provider (or
     * gateway) error's typed code, an upstream body that ended without a finish, the client leaving, or the stream's
     * own timeout. Never derived from the HTTP status, which a committed stream cannot change.
     */
    private String terminalErrorType(reactor.core.publisher.SignalType signal, Throwable error, String cancel, boolean truncatedStream,
                                     ChatCompletionRequest request) {
        if (error != null) {
            return streamErrorType(error, request);
        }
        if (signal == reactor.core.publisher.SignalType.CANCEL) {
            return cancel != null ? cancel : dev.pointsman.gateway.tenancy.UsageRecorder.STREAM_CANCELLED;
        }
        if (truncatedStream) {
            return dev.pointsman.gateway.tenancy.UsageRecorder.UPSTREAM_TRUNCATED;
        }
        return null;
    }

    /** PF-AO-2: the same outcome for the serving dispatch's error_class (the existing names: a class, or a signal). */
    private static String terminalErrorClass(reactor.core.publisher.SignalType signal, Throwable error, String cancel, boolean truncatedStream) {
        if (error != null) {
            return error.getClass().getSimpleName();
        }
        if (signal == reactor.core.publisher.SignalType.CANCEL) {
            return dev.pointsman.gateway.tenancy.UsageRecorder.STREAM_TIMEOUT.equals(cancel) ? "TIMEOUT" : "CANCEL";
        }
        return truncatedStream ? "TRUNCATED" : null;
    }

    private long admittedPrompt(ChatCompletionRequest request, RoutingOutcome.Capture routing) {
        return routing.admittedPromptTokens() != null ? routing.admittedPromptTokens()
                : tokenEstimator.promptEstimate(request); // direct unit callers without admission
    }

    /** Final attempt trust governs every internal consumer, including an earlier usage-bearing chunk. The raw
     *  counts stay available for auditing; only bookedUsage applies admission's monetary/token floor. Bytes already
     *  delivered to the client cannot be rewritten. Abort/error settlement uses this same finalization boundary. */
    private ChatCompletionResponse finalStreamResponse(ChatCompletionResponse assembled, ChatCompletionRequest request,
                                                        StreamAccumulator accumulator, RoutingOutcome.Capture routing) {
        return dev.pointsman.gateway.proxy.NativeUsageCapture.finalizeResponse(assembled, routing.servingIdentity(),
                admittedPrompt(request, routing), accumulator.estimatedCompletionTokens());
    }

    private ExecutionResult streamResult(ChatCompletionResponse assembled, ChatCompletionRequest request,
                                         StreamAccumulator accumulator, RoutingOutcome.Capture routing) {
        if (assembled.usage() != null) {
            dev.pointsman.gateway.api.dto.Usage booked = bookedUsage(assembled.usage(), routing, assembled.model());
            return ExecutionResult.upstream(assembled.model(), routing.servedProvider(),
                    routing.servedProviderCredential(),
                    routing.physicalAttemptId(), booked, requestAdmission.costOf(routing.pricingSnapshot(), assembled.model(), booked));
        }
        long prompt = admittedPrompt(request, routing);
        long completion = accumulator.estimatedCompletionTokens();
        String nativeVerdict = routing.servingIdentity() == null ? null : routing.servingIdentity().unverified();
        if (nativeVerdict != null) {
            // AO-R2: the provider DID report usage and the native check did not trust it, but the SDK mapped none (a
            // reinterpreted 0/0 Messages usage is dropped as empty). The stream is booked as the untrusted booking -
            // floored at the attempt's reservation - never as a small estimate read off nothing.
            dev.pointsman.gateway.api.dto.Usage untrusted = new dev.pointsman.gateway.api.dto.Usage(
                    (int) Math.min(Integer.MAX_VALUE, prompt), (int) Math.min(Integer.MAX_VALUE, completion),
                    (int) Math.min(Integer.MAX_VALUE, prompt + completion)).unverifiedBecause(nativeVerdict);
            dev.pointsman.gateway.api.dto.Usage booked = bookedUsage(untrusted, routing, assembled.model());
            return ExecutionResult.upstream(assembled.model(), routing.servedProvider(),
                    routing.servedProviderCredential(), routing.physicalAttemptId(), booked,
                    requestAdmission.costOf(routing.pricingSnapshot(), assembled.model(), booked));
        }
        return ExecutionResult.estimated(assembled.model(), routing.servedProvider(),
                routing.servedProviderCredential(),
                routing.physicalAttemptId(), prompt, completion, costOf(assembled.model(), prompt, completion, routing));
    }

    /**
     * Native usage trust (20 October 2026), corrected by AO-R2: the usage a request settles with, sync or stream. A
     * provider usage the native capture could not trust is booked at no less than admission reserved - its counts at the
     * prompt estimate and output reservation, its MONEY at the serving attempt's own reservation (or, when that attempt's
     * gate reserved nothing, the pinned full-rate price of the admitted amounts for {@code model}). No refund below the
     * reservation, never a small bill read off numbers that do not add up; a trusted usage is returned unchanged.
     */
    private dev.pointsman.gateway.api.dto.Usage bookedUsage(dev.pointsman.gateway.api.dto.Usage usage,
                                                             RoutingOutcome.Capture routing, String model) {
        if (usage == null || !usage.untrusted()) {
            return usage;
        }
        Long prompt = routing == null ? null : routing.admittedPromptTokens();
        Long output = routing == null ? null : routing.admittedOutputTokens();
        BigDecimal money = routing == null ? null : routing.servingReservedCost();
        if (money == null && (prompt != null || output != null)) {
            long p = prompt == null ? 0L : prompt;
            long o = output == null ? 0L : output;
            money = requestAdmission.costOf(routing.pricingSnapshot(), model,
                    new dev.pointsman.gateway.api.dto.Usage((int) Math.min(Integer.MAX_VALUE, p),
                            (int) Math.min(Integer.MAX_VALUE, o), (int) Math.min(Integer.MAX_VALUE, p + o)));
        }
        return dev.pointsman.gateway.proxy.NativeUsageCapture.floorToAdmitted(usage, prompt, output, money);
    }

    /** Per-model cost for the streaming settlement: DELEGATED, never a second implementation.
     *  Pricing is the chokepoint where the counter, the ledger and the trace must agree, so it
     *  lives once - in the admission seam - and this path asks it rather than repeating it. */
    private BigDecimal costOf(ChatCompletionResponse response) {
        return response == null ? BigDecimal.ZERO
                : requestAdmission.costOf(response.model(), response.usage());
    }

    private BigDecimal costOf(String model, long promptTokens, long completionTokens, RoutingOutcome.Capture routing) {
        return requestAdmission.costOf(routing.pricingSnapshot(), model,
                new dev.pointsman.gateway.api.dto.Usage((int) promptTokens, (int) completionTokens, (int) (promptTokens + completionTokens)));
    }








    /**
     * The CACHE-namespace scope for this request (NOT the rate-limit/usage/budget scope, which
     * key off the bundle): org, else key, else a per-request anonymous salt (C-1), so two
     * anonymous users never share a cache entry under {@code require-virtual-key=false}. The
     * cache-namespace invariant (#2) is enforced THROUGH this string - it is the first hashed
     * field of every L1 key and the whole L2 namespace prefix.
     *
     * <p>KNOWN PROPERTY, NOT A BUG (data-plane-scope.md 7.1, the comment that doc obliged this
     * function to carry): the value holds three different kinds of thing - an org id, a key id,
     * or a salt. Its historical guardrail consumer looked up per-organisation overrides with it,
     * so a key-only or anonymous caller resolved to GLOBAL guardrails; that degradation is safe
     * in direction (global is the operator's own position) and guardrail resolution now walks
     * the scope path, leaving this string as the null-path fallback there. Replacing it with a
     * resolved path CHANGES CACHE KEY DERIVATION (7.2): the isolation pins must be re-run
     * deliberately against any new derivation, never inherited.
     */
    private static String cacheScope(IdentityBundle bundle) {
        if (bundle != null) {
            if (bundle.orgId() != null) {
                return bundle.orgId().toString();
            }
            if (bundle.keyId() != null) {
                return bundle.keyId().toString();
            }
        }
        return dev.pointsman.gateway.cache.CacheScopes.anonScope();
    }


    /**
     * Sets {@code X-RateLimit-Remaining-{Requests,Tokens}} from the gateway decision — omitting a metric
     * that is unlimited ({@link Long#MAX_VALUE}) or unknown ({@code < 0}). Called synchronously before the
     * response commits, so it lands on streaming, cache-hit, replay, and sync alike.
     */
    /** A WARN rule's number NEVER appears here, however tight - deliberately, though the
     *  opposite choice looks equally reasonable from the outside: these headers report the
     *  constraint that will actually stop the caller, and a warn will not, so surfacing its
     *  (often tighter) number would make a binding number ambiguous. The engine's reserve
     *  folds only GATING counters into the remaining it returns. */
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
     * Streams from the provider. Every chunk is accumulated: the assembled answer is what the
     * ledger row, the counter reconcile, the budget reconcile, the span's cost tag and the bandit
     * reward all read, so the accumulator is the ACCOUNTING tee first and the cache tee second.
     * When {@code cacheTenantId} is non-null (streaming cache enabled, miss path) the assembled
     * answer is ALSO stored on <em>successful</em> completion - never on error or client cancel,
     * so partial streams are never cached. Storage is fail-open. A null {@code cacheTenantId}
     * switches off the store and nothing else: the two tees were one null until review finding
     * 8.1, and the flag named after the cache was silently disabling billing.
     */
    private SseEmitter buildSseEmitter(ChatCompletionRequest request, String cacheTenantId,
                                       CacheService.CacheControl cc, TemperatureMode tempMode,
                                       ContextMode ctxMode,
                                       ConcurrencySlot slot,
                                       dev.pointsman.gateway.ratelimit.LimitRuleEngine.Count ruleCount, IdentityBundle bundle, Map<String, String> requestHeaders,
                                       RoutingOutcome.Capture routing, PipelineContext pipeline,
                                       RouteDirectives directives,
                                       BudgetGate budgetGate,
                                       jakarta.servlet.http.HttpServletResponse servletResponse,
                                       StreamSettlementExecutor.Ticket accepted, dev.pointsman.gateway.registry.GenerationScope genScope) {
        accepted.handOffToStream();   // from here the stream's settlement closes the ticket, not the controller's return
        SseEmitter emitter       = new SseEmitter(sseTimeoutMs);
        AtomicLong startMs       = new AtomicLong(System.currentTimeMillis());
        // The receipt stamp, CAPTURED HERE on the request thread and carried into the closures:
        // the ledger write below runs in doFinally on a Reactor thread where the request-bound
        // ThreadLocal is empty, so reading it there yields null - which is how every streamed
        // row ledgered null latency while the sync half showed real numbers. The streamTraceId
        // pattern (invariant #3's snapshot discipline) applied to the timestamp; falls back to
        // the emitter clock so the row never regresses to null even without the filter stamp.
        final long receiptMs = java.util.Objects.requireNonNullElse(receiptStartMs(), startMs.get());
        AtomicInteger chunkCount = new AtomicInteger(0);
        // Unconditional: see the javadoc. Its memory is the response text, the same buffer the
        // default (cache-on) configuration has always carried per in-flight stream.
        StreamAccumulator accumulator = new StreamAccumulator(streamAssemblyMaxChars, streamAssemblyMaxToolCalls);

        final Map<String, String> mdcSnapshot = MDC.getCopyOfContextMap();
        // The tracing twin of the MDC snapshot (invariant #3, belt and braces with Reactor's
        // automatic context propagation): a DIRECT handle to the server span + its traceId,
        // captured on the request thread — the Reactor callbacks run on other threads where
        // currentSpan() is not guaranteed. The server span stays open until async completion,
        // so tags set from callbacks (TTFT, serving enrichment) land as long as they precede
        // emitter.complete().
        final io.micrometer.tracing.Span serverSpan = tracing.currentSpan();
        final String streamTraceId = tracing.currentTraceId();
        // O-2: pointsman.* not gen_ai.* — SemConv has NO request-stream attribute; an invented gen_ai.* name
        // is a lie a backend will mis-map (the plan's governing rule), so this gateway fact is ours.
        dev.pointsman.gateway.observability.GatewayTracing.tag(serverSpan, "pointsman.request.stream", "true");
        final java.util.concurrent.atomic.AtomicBoolean firstChunk =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        // Assembled response + cost, computed ONCE in the onComplete callback; doFinally (the
        // ledger writer) reads them so span tag, counter reconcile, and ledger row share a single
        // evaluation. Empty on abort/error — doFinally then computes the partial itself.
        final java.util.concurrent.atomic.AtomicReference<ChatCompletionResponse> assembledOnComplete =
                new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<ExecutionResult> resultOnComplete =
                new java.util.concurrent.atomic.AtomicReference<>();

        auditLogger.logStreamStart(request);

        // The routing decision fires synchronously inside router.stream() (during Flux construction,
        // before any subscription), recording the RoutingOutcome into the request's capture. The
        // callbacks below read the CAPTURE, never a copy taken here: the streaming ladder
        // (REQ-S9-05) re-records the outcome at the first chunk when a pre-first-byte failure made
        // a different arm serve, and that re-record lands after subscription, on a Reactor thread.
        // A copy taken at this line is the arm that was PICKED; the capture holds the arm that
        // SERVED. Until review finding 8.2 the completion callback rewarded the copy, so a failed
        // arm was credited with the success it did not produce and the arm that served learned
        // nothing (the first-chunk decoration and the error callback already read the capture;
        // the completion callback predates the ladder and was never brought across). The capture
        // is a plain object with a volatile field, readable from any thread - the reason it
        // replaced the ThreadLocal in the first place.
        // contextCapture(): the EXPLICIT trace-context snapshot into the subscriber context —
        // Spring AI's stream observation reads its parent from the Reactor ContextView (not the
        // ThreadLocal), and without this capture the provider span starts as an ORPHAN root in a
        // separate trace (found by the shape test's first run). The automatic-propagation hook
        // (OtelTracingConfig) is the blanket; this is the deterministic belt.
        // NG-1: wrap with the mid-stream idle timeout (post-first-chunk only). A stall past the idle window
        // surfaces as onError HERE (downstream of the ladder) → the error consumer's existing terminal path
        // (in-band SSE error + serving-arm penalty + partial reconcile) — never a re-route/model switch.
        reactor.core.publisher.Flux<dev.pointsman.gateway.api.dto.ChatChunk> streamFlux =
                streamIdleTimeout.apply(
                        router.stream(request, requestHeaders, routing, pipeline, directives, budgetGate).contextCapture(),
                        request.model());

        // D-A5: the terminal error, read by doFinally (which receives only the signal type).
        final java.util.concurrent.atomic.AtomicReference<Throwable> streamError =
                new java.util.concurrent.atomic.AtomicReference<>();
        // The status the client received, as the request's own callbacks set it. doFinally must not read servletResponse:
        // it runs after the terminal consumer called emitter.complete(), which hands the response back to the container,
        // and reading it there raced Tomcat recycling it. When the race was lost the settlement threw before anything
        // ran and Reactor dropped the error (mixed smoke of 16 September: 143 of 30,001 completed streams with no ledger
        // row, no settled dispatch and their budget reservation still held). Pinned by StreamSettlementResponseGuardTest.
        final java.util.concurrent.atomic.AtomicInteger clientStatusSet =
                new java.util.concurrent.atomic.AtomicInteger(servletResponse.getStatus());
        // PF-AO-2 (trust completion, 20 Oct 2026): WHY a committed stream ended, recorded apart from the HTTP status (which
        // is 200 once the first chunk went out): who disposed the subscription, and whether the provider's body ended
        // without a finish. Read by doFinally for the usage row's error_type and the serving dispatch's error_class.
        final java.util.concurrent.atomic.AtomicReference<String> cancelCause = new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicBoolean truncated = new java.util.concurrent.atomic.AtomicBoolean();
        Disposable.Swap subscription = reactor.core.Disposables.swap();
        // Install lifecycle disposal before subscribing: a synchronous producer can finish
        // or lose the client before subscribe returns its Disposable.
        emitter.onCompletion(subscription::dispose);
        emitter.onTimeout(() -> {
            cancelCause.compareAndSet(null, dev.pointsman.gateway.tenancy.UsageRecorder.STREAM_TIMEOUT);
            subscription.dispose();
        });
        emitter.onError(ex -> {
            cancelCause.compareAndSet(null, dev.pointsman.gateway.tenancy.UsageRecorder.CLIENT_CANCELLED);
            subscription.dispose();
        });
        // Beneath the settling doFinally: an upstream cancel that throws (cqb2-g4drv, 7 Oct 2026 - the provider chain's
        // overlapping buffer raced the client's cancel) would otherwise skip the settlement. See CancelContainment.
        subscription.update(dev.pointsman.gateway.streaming.CancelContainment.contain(streamFlux, cancelFailure -> {
                    meters.counter("gateway.stream.cancel.contained").increment();
                    log.warn("[stream] upstream cancel threw ({}); contained so the settlement runs trace={}",
                            cancelFailure.getClass().getSimpleName(), streamTraceId, cancelFailure);
                })
                .doOnNext(accumulator::add)
                .doOnError(streamError::set)
                // The settlement runs on its own thread and doFinally waits for it: the client's disconnect disposes the
                // subscription, the dispose INTERRUPTS the worker this callback runs on, and interruptible settlement work
                // failed there (a journal write closed; budget reconciles refused as "Redis command interrupted" and
                // swallowed, leaving whole reservations charged). See UninterruptibleSettlement.
                .doFinally(signalType -> streamSettlement.settle(accepted, () -> {
                    try {
                    // Fires exactly once on ON_COMPLETE (clean), ON_ERROR (provider), or CANCEL. A client
                    // socket abort → emitter terminal callback → subscription.dispose() → CANCEL propagates
                    // HERE, so the concurrency slot is released by the PRIMARY path, not the eviction backstop.
                    // On the clean path the onComplete callback already assembled the response and computed
                    // the cost (single evaluation — span tag, counter, ledger share it); on abort/error this
                    // computes the PARTIAL usage itself (no span enrichment: the span closed with the abort).
                    ChatCompletionResponse assembled = assembledOnComplete.get() != null
                            ? assembledOnComplete.get()
                            : (accumulator.hasContent() || accumulator.hasUsage()
                                    ? finalStreamResponse(accumulator.toResponse(), request, accumulator, routing) : null);
                    // ONE settlement value for every consumer below (September 2026 review, slice
                    // 2). On the clean path the onComplete callback built it and enriched the span
                    // with it; on abort/error it is built here from the PARTIAL stream. A stream
                    // that completed with content and no usage chunk is ESTIMATED - prompt from the
                    // request, output from what streamed, priced at the model that served - and
                    // every consumer (counters, budget, ledger) reads that one estimate. Until F01
                    // only the budget gate saw it, and the ledger and counters settled at zero.
                    ExecutionResult result = resultOnComplete.get() != null ? resultOnComplete.get()
                            : assembled != null ? streamResult(assembled, request, accumulator, routing) : null;
                    // WHEN SETTLEMENT CANNOT HAPPEN, DO NOT REFUND. An empty stream is two different
                    // facts wearing the same face. If the provider completed and produced nothing,
                    // or the ladder never reached a provider at all, nothing was generated and the
                    // reservation must come back. But if a provider's stream was subscribed and
                    // then the client went away, or the stream broke before a chunk could be
                    // decoded, the vendor may have begun inference and may bill for it. Reconciling to
                    // zero would discard that possible cost; the estimate is not invoice evidence.
                    // Settlement finding zero and settlement being impossible are not the same
                    // outcome, and only the first is a refund. The charge is the PROMPT estimate:
                    // based on the admitted prompt, with no generated-output estimate, and the same
                    // number the budget gate below already charges, so the three ledgers agree.
                    // D-A5, revised after review of e8a52182 (decided 2026-09-14). An error response establishes
                    // the HTTP outcome, not that nothing was generated or billed. No provider documents error
                    // responses or empty completions as unbilled in general, and none of the narrow documented
                    // exceptions is modelled. So a stream that produced nothing after its send left keeps the
                    // prompt-estimate charge, whether it was refused, broke, was cancelled or completed empty.
                    // The row carries the status the client received.
                    // Review of budget-recovery revision 4: a started subscription is not a delivered send. Only a
                    // send that left or may have left is charged; a stream whose every send was proven NOT_SENT is
                    // refunded below and still writes its request row.
                    // Ambiguous-send rule (13 Nov 2026): a stream that ended before any chunk on a send whose outcome is
                    // UNKNOWN, refused a resend with 502 upstream_outcome_unknown, is not charged to the tenant (the same
                    // as every failed synchronous attempt, decision A). Its dispatch stays recorded UNKNOWN as operator
                    // exposure. Everywhere below, "chargeable" is the delivery fact minus that one terminal outcome.
                    boolean chargeable = routing.possiblyDelivered() && !routing.terminalOutcomeUnknown();
                    boolean unsettled = assembled == null && chargeable;
                    // The onError consumer ran before this and recorded the mapped status it set while uncommitted.
                    int clientStatus = clientStatusSet.get();
                    long unsettledPrompt = unsettled ? admittedPrompt(request, routing) : 0L;
                    if (unsettled) {
                        String attemptedModel = routing.startedStreamModel() != null
                                ? routing.startedStreamModel() : request.model();
                        BigDecimal estimatedCost = costOf(attemptedModel, unsettledPrompt, 0L, routing);
                        ruleCount.reconcile(unsettledPrompt, estimatedCost);
                        usageRecorder.recordUnsettled(bundle, attemptedModel, routing.servedProvider(),
                                (int) unsettledPrompt, estimatedCost, System.currentTimeMillis() - receiptMs,
                                streamTraceId, routing.servedProviderCredential(), routing.physicalAttemptId(),
                                routing.requestIdentity(), clientStatus, ruleCount.settlementReservation());
                        log.warn("[stream] settlement unavailable for a served request ({}): a send left or may "
                                + "have left and no provider usage arrived (provider usage UNKNOWN), so the prompt "
                                + "estimate stands charged rather than refunded", signalType);
                    } else if (result == null && !chargeable) {
                        // Nothing reached a provider (every send proven NOT_SENT, or refused before any stream began):
                        // a RELEASE of the reservation - the same counter arithmetic as reconcile(0, 0), and with the
                        // manifest on the rows say RELEASED rather than settled at zero (slice S3; the failure row
                        // below settles nothing).
                        ruleCount.release();
                    } else {
                        // real or estimated usage on complete; partial on abort/error; zero when nothing streamed
                        ruleCount.reconcile(result == null ? 0L : result.totalTokens(),
                                result == null ? BigDecimal.ZERO : result.cost());
                    }
                    if (slot != null) {
                        slot.release();
                    }
                    // B-3: reconcile the SERVING attempt's budget with the same value the counters and
                    // the ledger settle on; with nothing assembled, the local tally (chars/4) of a
                    // truncated stream still charges — never free.
                    if (result != null) {
                        budgetGate.reconcileServing(result.promptTokens(), result.completionTokens(), result.cost());
                    } else if (chargeable) {   // a NOT_SENT-only stream (or a terminal UNKNOWN) has no serving charge
                        budgetGate.reconcileServing(admittedPrompt(request, routing),
                                accumulator.estimatedCompletionTokens());
                    }
                    // PF-AO-2: the terminal outcome, apart from the status the client received (200 once committed)
                    String terminalError = terminalErrorType(signalType, streamError.get(), cancelCause.get(),
                            truncated.get(), request);
                    if (result != null) {
                        usageRecorder.record(bundle, routing.requestIdentity(), result, clientStatus, terminalError, streamTraceId,
                                System.currentTimeMillis() - receiptMs, ruleCount.settlementReservation());   // durable ledger write
                    } else if (routing.didStartProviderStream() && !chargeable) {
                        // Every send was proven not to have left: no exposure and refunded above, but still one
                        // request row, so the request intent written at the first dispatch settles now and not at
                        // the next restart.
                        usageRecorder.recordFailure(bundle, request.model(), routing.servedProvider(), clientStatus,
                                streamErrorType(streamError.get(), request), System.currentTimeMillis() - receiptMs,
                                streamTraceId, routing.requestIdentity());
                    } else if (!routing.didStartProviderStream() && streamError.get() != null) {
                        // Refused inside the stream pipeline before any provider stream started (a budget refusal or
                        // fence raised by the router). The same refusal of a synchronous request writes its row through
                        // GatewayExceptionHandler, but a stream delivers it in-band and the handler never sees it, so
                        // without this the request left no row at all (mixed smoke of 16 September: 42 streams refused
                        // 503 budget_recovering at startup). One request row, uncharged, with the status the client got.
                        boolean cleanRefusal = RequestAdmission.isCleanPreSendRefusal(streamError.get());   // fast-refusal (9 Nov)
                        boolean timedRefusal = refusalDiagnostics != null && cleanRefusal;
                        long rowStart = System.nanoTime();
                        String rowOutcome = "written";
                        try {
                            // Follow-up 3: a stream refused at journal admission before any provider stream started has
                            // no provider obligation; its optional failure row is skipped rather than admitted into the
                            // saturated journal while this settlement (thread, journal unit, FD) waits for storage.
                            if (cleanRefusal) {
                                rowOutcome = "skipped";
                                if (refusalDiagnostics != null) refusalDiagnostics.cleanRefusal(
                                        routing.requestIdentity().requestId(),
                                        // fast-refusal v4 (9 Nov): the one reason helper, as on the synchronous path. The journal-only
                                        // helper answered null for the manifest refusal and the stream left no proof (stage 148).
                                        RequestAdmission.cleanPreSendRefusalReason(streamError.get()),
                                        "stream", clientStatus);
                            } else {
                                usageRecorder.recordFailure(bundle, request.model(), routing.servedProvider(),
                                        clientStatus, streamErrorType(streamError.get(), request),
                                        System.currentTimeMillis() - receiptMs, streamTraceId,
                                        routing.requestIdentity());
                            }
                        } catch (dev.pointsman.gateway.tenancy.UsageJournal.JournalUnavailableException unavailable) {
                            rowOutcome = unavailable.admissionRefused() ? "refused" : "failed";
                            // Bounded-journal round (28 Sep 2026): a stream the journal refused (io_saturated, capacity)
                            // has its failure row refused for the same reason. Nothing was dispatched and nothing is
                            // left to settle, exactly as for a synchronous refusal, whose row GatewayExceptionHandler
                            // skips non-fatally; it is not a settlement failure. The journal counts every refusal.
                            // Any OTHER journal failure keeps the loud settlement-failure path below.
                            if (!unavailable.admissionRefused()) throw unavailable;
                            String suffix = JOURNAL_REFUSAL_LOG.allow("stream-refused");
                            if (suffix != null) log.warn("[stream] failure-ledger row skipped (non-fatal; no provider stream"
                                    + " started): {}{}", unavailable.getMessage(), suffix);
                        } finally {
                            if (timedRefusal) refusalDiagnostics.completedStream(receiptMs, routing.requestIdentity().requestId(),
                                    rowOutcome, System.nanoTime() - rowStart);
                        }
                    }
                    // The outbound tally, the FOURTH consumer of this completion and the one nothing
                    // ever wired. Only the synchronous attempt recorded to the health registry, so
                    // every per-provider and per-credential TPM ceiling counted synchronous traffic
                    // only - and on a deployment where most chat traffic streams, those ceilings saw
                    // a fraction of reality and would let the fleet run past a vendor quota. Same
                    // class as the in-memory tallies the multi-instance work fixed: a control that
                    // accepts a number, reports it, and enforces something else. Arc G's per-member
                    // ceilings and the rate-limit-aware strategy's headroom correction both read
                    // this, so a half-blind tally made both wrong in the same direction.
                    recordOutboundForStream(routing, assembled, request, accumulator, unsettledPrompt);
                    // V52: settle the send whose first chunk reached the client, with what was observed of it.
                    dev.pointsman.gateway.tenancy.ProviderDispatch serving = routing.servingDispatch();
                    if (serving != null) {
                        if (result != null && result.provenance() != ExecutionResult.Provenance.UNKNOWN) {
                            var observed = result.provenance() == ExecutionResult.Provenance.OBSERVED
                                    ? dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.OBSERVED
                                    : dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.ESTIMATED;
                            // PF-AO-2: HTTP 200 and the accounting provenance stay; the physical outcome is recorded too
                            usageRecorder.settleDispatch(serving.settled(observed, 200,
                                    terminalErrorClass(signalType, streamError.get(), cancelCause.get(), truncated.get()),
                                    result.promptTokens(), result.completionTokens(), result.cost(),
                                    result.provenance().name(), result.servedModel(),
                                    routing.servingIdentity() == null ? null : routing.servingIdentity().reported()));
                        } else {
                            // F-4 (PF-AO-2): a stream whose first chunk carried no content and no usage (a role-only
                            // chunk, then the caller left) still records HOW it ended - the cancellation, timeout or
                            // error - and the identity it reported; its usage stays UNKNOWN (null, never zero)
                            usageRecorder.settleDispatch(serving.settled(
                                    dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.UNKNOWN, null,
                                    terminalErrorClass(signalType, streamError.get(), cancelCause.get(), truncated.get()),
                                    null, null, null, "UNKNOWN", null,
                                    routing.servingIdentity() == null ? null : routing.servingIdentity().reported()));
                        }
                    }
                    } catch (RuntimeException settlementFailure) {
                        // A settlement that throws here is otherwise invisible: Reactor drops errors raised in doFinally,
                        // without the request's context. It leaves a request unsettled and a reservation held, so it
                        // must be loud and attributable. MDC is deliberately not restored here; the ids are explicit.
                        meters.counter("gateway.stream.settlement.failures").increment();
                        log.error("[stream] settlement FAILED ({}) trace={} request={}: the request may be unsettled and "
                                        + "its budget reservation held", signalType, streamTraceId,
                                routing.requestIdentity() == null ? null : routing.requestIdentity().requestId(),
                                settlementFailure);
                    } finally {
                        if (slot != null) slot.release();
                    }
                }))
                .subscribe(
                        chunk -> {
                            restoreMdc(mdcSnapshot);
                            try {
                                if (firstChunk.compareAndSet(false, true)) {
                                    // S10 serve decoration, strictly pre-commit: the response
                                    // flushes on THIS send, so headers set here still apply.
                                    RoutingOutcome servingNow = routing.get();
                                    String servedModel = servingNow != null && servingNow.armId() != null
                                            && servingNow.armId().indexOf(':') > 0
                                            ? servingNow.armId().substring(servingNow.armId().indexOf(':') + 1)
                                            : request.model();
                                    decorateServe(servletResponse, routing,
                                            pipeline == null ? null : pipeline.snapshot(), servedModel,
                                            pipeline == null ? null : pipeline.outcome(), bundle);
                                    // TTFT, measured at the first chunk EMITTED TO THE CLIENT (this seam,
                                    // not the provider's) — seconds, under the SemConv v1.37 name (O-2:
                                    // gen_ai.server.time_to_first_token; the old response.time_to_first_chunk
                                    // was an invented gen_ai.* name).
                                    long ttftMs = System.currentTimeMillis() - startMs.get();
                                    dev.pointsman.gateway.observability.GatewayTracing.tag(serverSpan,
                                            "gen_ai.server.time_to_first_token",
                                            String.format(Locale.ROOT, "%.3f", ttftMs / 1000.0));
                                    // O-5 golden SLO: the streaming first-token latency as a HISTOGRAM
                                    // (buckets enabled in application.yml → carries an exemplar to this
                                    // trace). No labels — the streaming-TTFT distribution is one signal.
                                    meters.timer("gateway.stream.ttft")
                                            .record(ttftMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                                }
                                chunkCount.incrementAndGet();
                                SseEmitterWrites.send(emitter, SseEmitter.event()
                                        .data(objectMapper.writeValueAsString(chunk)));
                            } catch (JsonProcessingException e) {
                                log.error("JSON serialisation error during SSE stream", e);
                                streamError.compareAndSet(null, e);   // PF-AO-2: a terminal failure, never a cancel
                                sendInBandErrorAndComplete(emitter, request, e);
                            } catch (IOException e) {
                                cancelCause.compareAndSet(null, dev.pointsman.gateway.tenancy.UsageRecorder.CLIENT_CANCELLED);
                                subscription.dispose();
                                log.debug("SSE write failed (client likely disconnected): {}",
                                        e.getMessage());
                                completeAfterClientLeft(emitter, e);
                            } finally {
                                MDC.clear();
                            }
                        },
                        ex -> {
                            restoreMdc(mdcSnapshot);
                            try {
                                reportAttemptFailures(routing);       // pre-first-byte hops (REQ-S9-07)
                                observeCost(routing, null, false, firstChunk.get());
                                if (firstChunk.get()) {
                                    // Post-first-chunk failure: the SERVING arm failed mid-serve
                                    // (REQ-S9-05) — routing.get() holds it (re-recorded at first chunk).
                                    reportFailureReward(routing.get());
                                }
                                auditLogger.logError(request, "unknown", ex);   // the allowlisted summary, never the body (inv. 5)
                                // Before any emitted chunk the transport status is still ours to set.
                                // After commitment, the established SSE error event remains the only channel.
                                if (!firstChunk.get() && !servletResponse.isCommitted()) {
                                    var typed = ex instanceof dev.pointsman.gateway.exception.GatewayException ge
                                            ? ge : exceptionMapper.map("gateway", request.model(), ex);
                                    servletResponse.setStatus(typed.getHttpStatus());
                                    clientStatusSet.set(typed.getHttpStatus());
                                }
                                sendInBandErrorAndComplete(emitter, request, ex);
                            } finally {
                                MDC.clear();
                            }
                        },
                        () -> {
                            restoreMdc(mdcSnapshot);
                            try {
                                long streamElapsed = System.currentTimeMillis() - startMs.get();
                                auditLogger.logStreamEnd(request, streamElapsed, chunkCount.get());
                                // Assemble + cost ONCE, and enrich the server span BEFORE the emitter
                                // completes — completion ends the async request and closes the span;
                                // anything tagged after would be dropped. doFinally reuses both values.
                                // Assembly-for-the-ledger: usage alone is enough (a reasoning-only
                                // stream billed real tokens with nothing visible - see
                                // StreamAccumulator.hasUsage). The CACHE gate below stays stricter.
                                if (accumulator.hasContent() || accumulator.hasUsage()) {
                                    ChatCompletionResponse assembled = finalStreamResponse(accumulator.toResponse(),
                                            request, accumulator, routing);
                                    assembledOnComplete.set(assembled);
                                    ExecutionResult result = streamResult(assembled, request, accumulator, routing);
                                    resultOnComplete.set(result);
                                    tagServing(serverSpan, routing.get(), result.cost());
                                }
                                if (accumulator.isComplete()) {
                                    SseEmitterWrites.send(emitter, SseEmitter.event().data("[DONE]"));
                                    emitter.complete();
                                } else {
                                    // v1 qualification gate 4 (Q04.14, 25 September 2026): the provider's body ENDED
                                    // without any finish_reason - a dropped connection reaches Reactor as onComplete.
                                    // [DONE] means success, so the client gets the in-band error event instead and can
                                    // tell a truncated answer from a complete one; measured before: two chunks and
                                    // [DONE]. Only the client's view changes: settlement, charging, the cache gate and
                                    // the bandit accounting below are exactly as before (an empty or partial stream
                                    // keeps its ruled UNKNOWN/estimate treatment, and is never cached).
                                    meters.counter("gateway.stream.truncated").increment();
                                    truncated.set(true);   // PF-AO-2: recorded as the stream's terminal outcome
                                    SseEmitterWrites.send(emitter, SseEmitter.event().data(objectMapper.writeValueAsString(
                                            ErrorEnvelope.of("the upstream provider ended the stream without finishing it;"
                                                            + " the answer is incomplete", "provider_error", null,
                                                    "upstream_stream_truncated"))));
                                    emitter.complete();
                                }
                                // Stream finished cleanly → write-through the assembled answer (fail-open).
                                if (assembledOnComplete.get() != null) {
                                    // T-6: "cleanly" is not the same question as "completely". A
                                    // provider body can simply END, which reaches Reactor as
                                    // onComplete with no finish_reason ever seen - a TRUNCATED
                                    // answer wearing a clean signal. Caching that serves the
                                    // truncation to every later identical request, permanently.
                                    // The ledger below is deliberately NOT gated: partial output
                                    // was still generated and still costs, so it is still charged.
                                    // Assembly no longer implies content (usage-only assemblies
                                    // ledger), but no content guard is needed here: cacheability
                                    // (including "never cache an empty completion") has ONE
                                    // chokepoint, CacheService.isCacheable - proven by the pin
                                    // that streams a usage-only response twice and gets MISS.
                                    if (cacheTenantId != null && accumulator.isComplete()) {
                                        cacheService.store(request, assembledOnComplete.get(), cacheTenantId,
                                                cc, tempMode, ctxMode, genScope);
                                    }
                                    // Bandit accounting, the sync path's shape (REQ-S9-07): every arm
                                    // that failed before the first byte takes the error penalty, and the
                                    // reward lands on the arm that SERVED - read off the capture now,
                                    // after any re-record, never the pick copied at construction (8.2).
                                    // Latency is the full stream duration from the decision.
                                    RoutingOutcome served = routing.get();
                                    reportAttemptFailures(routing);
                                    long banditLatency = System.currentTimeMillis()
                                            - (served != null && served.decisionId() != null
                                                    ? served.callStartMs() : startMs.get());
                                    if (accumulator.isComplete()) {
                                        reportReward(served, banditLatency, assembledOnComplete.get(), true, bundle,
                                                routing.pricingSnapshot());
                                        observeCost(routing, assembledOnComplete.get(), true, false);
                                    } else {
                                        // N3 (PF-AO-2): a truncated answer reached the client as an error; the serving
                                        // arm is taught a failure, never a success it did not produce
                                        reportFailureReward(served);
                                        observeCost(routing, null, false, true);
                                    }
                                }
                            } catch (IOException e) {
                                cancelCause.compareAndSet(null, dev.pointsman.gateway.tenancy.UsageRecorder.CLIENT_CANCELLED);
                                subscription.dispose();
                                log.debug("Could not send [DONE] marker: {}", e.getMessage());
                                completeAfterClientLeft(emitter, e);
                            } finally {
                                MDC.clear();
                            }
                        }
                ));

        return emitter;
    }

    /**
     * OpenAI's streaming contract on mid-stream failure: deliver one final in-band
     * {@code data: {"error": {message, type, param, code}}} event, then complete the stream
     * <em>normally</em> — {@code [DONE]} means success, so an errored stream must never send it.
     * The in-band event is what lets SDKs raise a typed error instead of "connection dropped".
     *
     * <p>The throwable is typed exactly like the sync path: providers already {@code onErrorMap}
     * to {@link GatewayException} with the real provider name, so the mapper here is only the
     * fallback for raw throwables (serialisation failures, circuit-breaker rejections). The same
     * sanitization applies — a mid-stream upstream-401 emits the fixed
     * {@code provider_auth_misconfigured} message, never the raw provider body.
     *
     * <p>{@code completeWithError} remains only as the fallback when the error write itself throws
     * (client already gone — the disconnect handler absorbs it).
     */
    /**
     * Completing an emitter whose client has already gone. When the write failed because the client disconnected,
     * Tomcat has usually already run AsyncListener.onError for the request, and {@code completeWithError} then throws
     * IllegalStateException ("attempted to use the AsyncContext after an error") from a non-container thread; thrown
     * out of a Reactor consumer it became onErrorDropped - 27,534 ERROR lines with no request id on one replica of the
     * two-hour mixed soak of 17 September, all from this path (traced by stack; the disconnect cohorts produce them).
     * Only that state is tolerated here; the settlement runs elsewhere and is unaffected either way.
     */
    private void completeAfterClientLeft(SseEmitter emitter, Throwable cause) {
        try {
            emitter.completeWithError(cause);
        } catch (IllegalStateException alreadyErrored) {
            log.debug("emitter already ended by the container (client gone): {}", alreadyErrored.getMessage());
        }
    }

    private void sendInBandErrorAndComplete(SseEmitter emitter, ChatCompletionRequest request,
                                            Throwable ex) {
        dev.pointsman.gateway.exception.GatewayException typed =
                ex instanceof dev.pointsman.gateway.exception.GatewayException ge
                        ? ge
                        : exceptionMapper.map("gateway", request.model(), ex);
        try {
            emitter.send(SseEmitter.event().data(objectMapper.writeValueAsString(
                    PublicError.envelope(typed))));
            emitter.complete();   // error event delivered → clean termination, WITHOUT [DONE]
        } catch (Exception writeFailed) {
            log.debug("Could not write the in-band SSE error event (client likely gone): {}",
                    writeFailed.getMessage());
            completeAfterClientLeft(emitter, ex);
        }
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
