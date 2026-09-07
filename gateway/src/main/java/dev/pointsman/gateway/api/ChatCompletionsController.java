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
import dev.pointsman.gateway.routing.PipelineContext;
import dev.pointsman.gateway.routing.Requirements;
import dev.pointsman.gateway.routing.ResolutionOutcome;
import dev.pointsman.gateway.routing.ResolutionPolicy;
import dev.pointsman.gateway.identity.ApiKeyAuthentication;
import dev.pointsman.gateway.identity.IdentityBundle;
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

    /** Default SSE timeout: 5 minutes; most LLM responses complete well under this. */
    private static final long DEFAULT_SSE_TIMEOUT_MS = dev.pointsman.gateway.streaming.StreamingDefaults.SSE_TIMEOUT_MS;

    /** Configurable ({@code pointsman.streaming.sse-timeout-ms}) — a timeout fires the emitter's
     *  onTimeout → subscription.dispose() → CANCEL, the same terminal path as a client abort. */
    @Value("${pointsman.streaming.sse-timeout-ms:" + DEFAULT_SSE_TIMEOUT_MS + "}")
    private long sseTimeoutMs = DEFAULT_SSE_TIMEOUT_MS;

    private final ModelRouter            router;
    private final dev.pointsman.gateway.exception.ProviderExceptionMapper exceptionMapper;
    private final ModelResolver          modelResolver;
    private final ObjectMapper           objectMapper;
    private final ProviderCallLogger     auditLogger;
    private final CacheService           cacheService;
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

    public ChatCompletionsController(ModelRouter router,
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
                                     @Value("${pointsman.guardrails.expose-results-in-body:false}") boolean exposeGuardrailResultsInBody) {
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
        this.modelRegistry         = modelRegistry;
        this.tracing               = tracing;
        this.allowSetCalculator    = allowSetCalculator;
        this.allowSetShadow        = allowSetShadow;
        this.treeDecides           = treeDecides;
        this.cachePricingObserver  = cachePricingObserver;
        this.requirementsExtractor = requirementsExtractor;
        this.meters                = meters;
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

        // ── Stage 1: identity (the scope chain feeds A*) ──────────────────────────
        // ApiKeyAuthFilter authenticated this request (a real key's bundle, or the shared anonymous
        // identity when require-virtual-key=false). A null bundle (security-less test contexts)
        // gets the all-INHERIT chain: "no key" never means "no filter" (REQ-S3-12).
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        IdentityBundle bundle = auth instanceof ApiKeyAuthentication apiKeyAuth ? apiKeyAuth.identity() : null;
        String tenantId = cacheScope(bundle);   // C-1: anonymous scopes carry a per-request salt (no sharing)
        // ONE derivation, two consumers: observe() counts tenant-less resolutions (no_path - the
        // arc's steering number) and returns the derivation guardrail resolution walks - never a
        // second derivation. Zero queries by construction. A null return (derivation failure,
        // counted as error) means resolve by string - the way the request always has.
        dev.pointsman.gateway.core.shadow.ScopePathShadow.Derived derived =
                dev.pointsman.gateway.core.shadow.ScopePathShadow.observe(meters,
                        bundle == null ? null : bundle.appId(), bundle == null ? null : bundle.orgId());
        // Arc D step 4, the flip's PATH half: with the flag on, the request's path is LOADED
        // from the credential's stored scope (V26) - the only way an AUTHORED deep scope can
        // appear on live traffic - and the derivation stays as the counted fallback: an
        // unprojected scope or a pre-flip L2 bundle degrades to today's derivation, never to
        // an error, and the counter says how often (the flip doctrine: counted, not silent).
        final dev.pointsman.gateway.core.scope.ScopePath scopePath =
                resolveRequestPath(bundle, derived);
        IdentityBundle chain = bundle != null
                ? bundle : IdentityBundle.allInherit(null, true, IdentityBundle.Limits.NONE);
        // Arc D step 3: the tree-side composition beside the four-level intersection - counts
        // and names disagreements, never affects the answer. Flag-gated OFF until the overhead
        // gate's no-shadow baseline is banked (the shadow's cost is CPU-only via the snapshot,
        // but the gate is the arc's own rule and the flip records the measured delta).
        allowSetShadow.observe(meters, bundle, scopePath);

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

        // ── Stages 2+3 inside the RESOLVE span (O-1, G-A): ONE pinned snapshot → A* → requires(r) →
        // resolution over E(r) (Gate 1). The span carries the requested→resolved story and its reason;
        // a DENIED/NO_CAPABLE outcome error-marks it (tracing.in marks + rethrows) so the 403/400 is
        // legible in the trace. REQ-S2-01 unchanged: every decision reads THIS snapshot ─────────────
        record ResolvedStages(RegistrySnapshot snapshot, EffectiveAllowSet allowSet,
                              Requirements requirements, ResolutionOutcome outcome, String routeKey) { }
        final ChatCompletionRequest intake = request;   // effectively-final for the lambda (request is re-bound below)
        ResolvedStages stages = tracing.in("resolve", span -> {
            dev.pointsman.gateway.observability.GatewayTracing.tag(span, "gen_ai.request.model", intake.model());
            RegistrySnapshot snapshot = modelRegistry.snapshot();
            EffectiveAllowSet allowSet = effectiveAllowSet(chain, scopePath, snapshot);
            dev.pointsman.gateway.observability.GatewayTracing.event(span, "allowset.computed",
                    "pointsman.allowset.size", Integer.toString(allowSet.size()));
            if (allowSet.isEmpty()) {
                dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.resolution.reason", "denied");
                throw allowSetExhausted(allowSet, tenantId);   // 403, two flavors (REQ-S2-06)
            }
            Requirements requirements = requirementsExtractor.extract(intake);
            ResolutionPolicy policy = ResolutionPolicy.effective(
                    globalUnknownModel, globalOnDenied, bundle, routingModeHeader);
            ResolutionOutcome outcome = modelResolver.resolve(
                    new ModelResolver.RawModel(intake.model(), chain.defaultModel(), intake),
                    requirements, allowSet, snapshot, policy);
            dev.pointsman.gateway.observability.GatewayTracing.event(span, "capability.filtered",
                    "pointsman.requires", requiresSummary(requirements),
                    "pointsman.eligible.size", Integer.toString(eligibleSize(outcome)));
            String routeKey = switch (outcome) {
                case ResolutionOutcome.Target t -> t.modelId();
                case ResolutionOutcome.RouteSet rs -> rs.tierOrGroup();
                case ResolutionOutcome.Denied d -> {
                    dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.resolution.reason", "denied");
                    throw new ModelAccessDeniedException(
                            d.requested(), d.catalogModel(), List.copyOf(allowSet.modelIds()));
                }
                case ResolutionOutcome.NoCapable nc -> {
                    dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.resolution.reason", "no_capable");
                    throw new NoCapableModelException(
                            nc.missingCapabilities(), nc.namedModel(), List.copyOf(allowSet.modelIds()));
                }
                case ResolutionOutcome.UnservableStrict us -> {
                    dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.resolution.reason", "unservable_strict");
                    throw new MissingModelException(us.requested());
                }
            };
            // O-2 duplicate collapse: ONE name for the resolved model everywhere — pointsman.model.resolved
            // (the established server-span name); pointsman.resolved_model is gone.
            dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.model.resolved", routeKey);
            dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.resolution.reason",
                    outcome instanceof ResolutionOutcome.Target t
                            ? t.reason().name().toLowerCase(Locale.ROOT)
                            : ((ResolutionOutcome.RouteSet) outcome).reason().name().toLowerCase(Locale.ROOT));
            if (outcome.disclosure().reasonChain().contains(ResolutionOutcome.Reason.REDIRECT)) {
                dev.pointsman.gateway.observability.GatewayTracing.event(span, "lifecycle.redirect",
                        "pointsman.lifecycle.from", outcome.disclosure().requested(),
                        "pointsman.lifecycle.to", outcome.disclosure().resolved());
            }
            dev.pointsman.gateway.observability.GatewayTracing.event(span, "resolved");
            return new ResolvedStages(snapshot, allowSet, requirements, outcome, routeKey);
        });
        RegistrySnapshot snapshot = stages.snapshot();
        EffectiveAllowSet allowSet = stages.allowSet();
        Requirements requirements = stages.requirements();
        ResolutionOutcome outcome = stages.outcome();
        String routeKey = stages.routeKey();   // re-bound if a DEGRADE rule substitutes below
        emitDisclosure(servletResponse, request, outcome, routingModeHeader);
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

        // X-Task-Type: validated at the door (unknown values 400 with the menu), then rides MDC
        // to strategy-select like INCLUDE_REASONING. Absent = the classifier decides, as today.
        String taskTypeHint = dev.pointsman.gateway.routing.bandit.TaskTypeClassifier.parseHint(taskTypeHeader);
        if (taskTypeHint != null) {
            MDC.put(ModelRouter.TASK_TYPE, taskTypeHint);
        }

        // Per-request overrides (null → configured defaults): how temperature > 0 is cached, and how
        // multi-turn conversation context is embedded/scoped.
        TemperatureMode tempMode = TemperatureMode.parse(temperatureModeHeader);
        ContextMode ctxMode = ContextMode.parse(contextModeHeader);

        // ── Stage 4: admission. Pricing binds to the RESOLVED id (REQ-S3-11) — a typo'd or alias
        // name cannot escape its target's price — and counters partition by (scope, model, type).
        // (Per-model LIMIT overrides do not exist: the old model_limits column was dead schema,
        // dropped in V21; per-level caps are the four Limits metrics.) With Redis disabled the
        // gateway bean is absent: rate limits are skipped (single-instance dev / H2).
        ConcurrencySlot slot = null;
        long estPrompt = tokenEstimator.promptEstimate(request);      // counted from message content
        long estOutput = tokenEstimator.outputEstimate(request);      // max_tokens (default-output-estimate, 4096)
        BigDecimal estCost = costOf(request.model(), estPrompt, estOutput);
        // THE RULES DECIDE: one atomic reservation over every rule counter this request touches,
        // and its verdict IS admission. Concurrency is the one surviving column dimension - a
        // gauge of the present, not a count over a window, no rule form by ruling.
        // A RULE CAN NAME A MODEL: the engine matches against the RESOLVED model (a Target's
        // answer), never the requested name - the same ruling REQ-S3-11 made for pricing, so an
        // alias cannot dodge a rule naming its target. A RouteSet has no single resolved model
        // at decision time; those requests carry no model attribute (the absent-attribute
        // ruling), and per-arm governance belongs to the ladder.
        dev.pointsman.gateway.ratelimit.LimitRuleEngine.Count ruleCount =
                limitRuleEngine.attempt(dev.pointsman.gateway.core.limit.RequestEndpoint.CHAT_COMPLETIONS,
                        bundle, scopePath, estPrompt + estOutput, estCost,
                        outcome instanceof ResolutionOutcome.Target ? routeKey : null,
                        null, sessionHeader);
        // THE RESERVATION IS OPEN FROM HERE TO EVERY EXIT. The engine reserved the request, the
        // token estimate and the cost estimate in one atomic write; each successful exit reconciles
        // tokens and cost to the truth and releases the concurrency slot taken below. Every THROW
        // between here and there must do the same, and until review finding 8.3 four of them did
        // not (the throttle refusal, a guardrail violation, the buffered-stream rethrow, a
        // synchronous throw out of router.stream()) - the slot leaked until the gauge's eviction
        // window passed, and the tokens and cost stayed burned for the window and the calendar
        // period, for calls that never reached a provider. One catch, not one release per site:
        // a site added later is covered by construction. abandonAdmission says what it does NOT
        // refund, and why.
        try {
            if (ruleCount.degradePending()) {
                // DEGRADE, the fourth rung: THE SUBSTITUTE RE-ENTERS THE DECISION - never a
                // variable swap. The rule's named target goes back through the SAME resolution
                // (the allow-set is enforced there, so a target outside the caller's allow-set
                // refuses exactly as if it had been requested - substitution cannot launder a
                // denied model; the door the allow-set work closed stays closed) and the SAME
                // admission (pricing and governance bind to what actually serves - REQ-S3-11 in
                // both directions - and the substitute's own model-qualified rules apply to it).
                // Single hop: the spent rule counts on but fires never, and any OTHER degrade
                // crossing on the re-entry refuses (the engine converts it - degradeExhausted).
                final String degradedFrom = routeKey;
                final String degradeTarget = ruleCount.degradeTo();
                java.util.UUID spentRule = ruleCount.degradeRuleId();
                ResolutionOutcome substituted = tracing.in("resolve-degrade", span -> {
                    dev.pointsman.gateway.observability.GatewayTracing.tag(span,
                            "pointsman.degrade.from", degradedFrom);
                    dev.pointsman.gateway.observability.GatewayTracing.tag(span,
                            "pointsman.degrade.to", degradeTarget);
                    return modelResolver.resolve(
                            new ModelResolver.RawModel(degradeTarget, chain.defaultModel(), intake),
                            requirements, allowSet, snapshot,
                            ResolutionPolicy.effective(globalUnknownModel, globalOnDenied, bundle,
                                    routingModeHeader));
                });
                routeKey = switch (substituted) {
                    case ResolutionOutcome.Target t -> t.modelId();
                    case ResolutionOutcome.RouteSet rs -> rs.tierOrGroup();
                    case ResolutionOutcome.Denied d -> throw new ModelAccessDeniedException(
                            d.requested(), d.catalogModel(), List.copyOf(allowSet.modelIds()));
                    case ResolutionOutcome.NoCapable nc -> throw new NoCapableModelException(
                            nc.missingCapabilities(), nc.namedModel(), List.copyOf(allowSet.modelIds()));
                    case ResolutionOutcome.UnservableStrict us ->
                            throw new MissingModelException(us.requested());
                };
                outcome = substituted;
                request = routeKey.equals(request.model()) ? request : request.withModel(routeKey);
                estCost = costOf(request.model(), estPrompt, estOutput);
                ruleCount = limitRuleEngine.attempt(
                        dev.pointsman.gateway.core.limit.RequestEndpoint.CHAT_COMPLETIONS,
                        bundle, scopePath, estPrompt + estOutput, estCost,
                        substituted instanceof ResolutionOutcome.Target ? routeKey : null, spentRule,
                        sessionHeader);   // the substitute is still the same session
                // DISCLOSURE IS MANDATORY - a silent substitution is a lie about what served. The
                // header names the fall; the resolution disclosure re-emits so X-Resolved-Model
                // tells the truth about what serves now.
                servletResponse.setHeader("X-Degraded", degradedFrom + "->" + routeKey
                        + (ruleCount.degradeExhausted()
                                ? " refused: a second degrade crossed and the hop is spent" : ""));
                emitDisclosure(servletResponse, request, substituted, routingModeHeader);
                tracing.tagCurrent("pointsman.model.resolved", routeKey);
            }
            final PipelineContext pipeline = new PipelineContext(snapshot, allowSet, requirements, outcome);
            String ruleRefusal = ruleCount.wouldRefuse();
            if (ruleRefusal != null
                    && (ruleRefusal.startsWith("rpm:") || ruleRefusal.startsWith("tpm:")
                            || ruleRefusal.startsWith("session:"))) {
                // The refusal rides the same exception through the same handler the column path
                // used, so its shape survives the columns. An rpm refusal suppresses the tokens
                // header (the column never emitted it there); a tpm refusal carries the requests
                // remaining - the deciding counters' own numbers. A "session:" refusal is a
                // STANDING HALT (or the crossing that wrote one): its retry hint is the remaining
                // halt, so the caller learns when it ends rather than guessing. Zero hint keeps
                // the handler's jittered default - byte-identical for every plain refusal.
                String[] refused = ruleRefusal.split(":", 2);
                boolean rpmFired = "rpm".equals(refused[0]);
                throw new RateLimitDeniedException(refused[0], refused[1],
                        rpmFired ? 0 : ruleCount.rpmRemaining(),
                        rpmFired ? Long.MAX_VALUE : 0,
                        ruleCount.retryAfterMillis());
            }
            if (bundle != null) {
                ConcurrencyDimension concurrency = concurrencyDimension.getIfAvailable();
                if (concurrency != null) {
                    ConcurrencySlot admitted = concurrency.admit(bundle, requestId());
                    if (!admitted.allowed()) {
                        throw new RateLimitDeniedException("concurrency", admitted.rejectedScope(),
                                ruleCount.rpmRemaining(), ruleCount.tpmRemaining());   // 429 (handler sets headers)
                    }
                    slot = admitted;                              // released after the provider call
                }
                // THROTTLE'S HOLD HAPPENS HERE - inside the concurrency slot this request now
                // occupies, so held requests are bounded by the concurrency rung and back-pressure
                // COMPOSES; a queue in front of the counters is the obvious-looking alternative,
                // and it would be a second admission mechanism with a capacity nobody configured.
                // (attempt() cannot hold: the slot is taken here, after the decision.) Inert unless
                // a throttle rule reported a wait; the settle's fresh re-attempt decides, and a
                // throttled refusal carries its DERIVED wait as the Retry-After hint.
                if (ruleCount.holdPending()) {
                    limitRuleEngine.settleHold(ruleCount);
                    String throttled = ruleCount.wouldRefuse();
                    if (throttled != null
                            && (throttled.startsWith("rpm:") || throttled.startsWith("tpm:"))) {
                        String[] refused = throttled.split(":", 2);
                        boolean rpmFired = "rpm".equals(refused[0]);
                        throw new RateLimitDeniedException(refused[0], refused[1],
                                rpmFired ? 0 : ruleCount.rpmRemaining(),
                                rpmFired ? Long.MAX_VALUE : 0,
                                ruleCount.retryAfterMillis());
                    }
                }
                // Emit remaining-quota headers SYNCHRONOUSLY now (reserve-time values), BEFORE any streaming
                // response commits and regardless of response path — so streaming / cache-hit / replay / sync
                // all carry them (avoids LiteLLM #27748, where a post-call hook dropped them on streaming).
                // The numbers are the rule counters' own; MAX (no rule spoke) is suppressed.
                emitRemainingHeaders(servletResponse, ruleCount.rpmRemaining(), ruleCount.tpmRemaining());
            }

            // ── S4: the per-attempt budget gate (REQ-S4-01/02). Reserve moved OUT of admit() and into the
            // ladder — this gate filters a RouteSet to the affordable subset (cheapest-first) and reserves per
            // attempt against the picked model's price. NONE when there's no identity or Redis budget is off.
            final BudgetGate budgetGate = buildBudgetGate(bundle, requirements, snapshot,
                    request, ruleCount, outcome, scopePath, sessionHeader);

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
            CacheService.CacheControl cc = CacheService.CacheControl.parse(cacheControlHeader);

            // The request's routing↔reward correlation carrier: the router records the RoutingOutcome
            // at decision time; reward reporting reads decisionId/callStartMs off it after the response.
            // Explicit and request-owned — the replacement for BanditStrategy's ThreadLocal side-channel.
            final RoutingOutcome.Capture routing = new RoutingOutcome.Capture();

            if (req.isStreaming()) {
                log.debug("streaming request model={}", req.model());
                servletResponse.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache");
                servletResponse.setHeader("X-Accel-Buffering", "no");

                // A-G3: an enforcing OUTPUT guardrail that redacts/blocks can't run on a live stream — so
                // buffer the full (guarded) response and replay it as SSE instead of streaming live.
                if (guardrailService.requiresStreamBuffering(gOverride, tenantId, scopePath)) {
                    log.debug("enforcing output guardrail active → buffer-and-replay this stream");
                    ChatCompletionResponse full;
                    try {
                        full = completeGuarded(req, tenantId, scopePath, cc, tempMode, ctxMode,
                                servletResponse, gOverride, allHeaders, routing, pipeline, directives, budgetGate,
                                gOutcome);
                    } catch (RuntimeException e) {
                        reportAttemptFailures(routing);   // REQ-S9-07: each FAILED arm, never a bystander
                        throw e;
                    }
                    auditLogger.logResponse(req, full, 0);
                    reportAttemptFailures(routing);       // hops that failed before the serving arm
                    reportReward(routing.get(), full, wasCacheHit(servletResponse), bundle);
                    decorateServe(servletResponse, routing, snapshot, full.model(), full, outcome, bundle);
                    // GR-2: buffered replay knows BOTH stages before the first byte — the header covers
                    // input AND output outcomes (the pin the live stream can't match).
                    emitGuardrailDisclosure(servletResponse, gOutcome);
                    // synchronous exit (buffered replay) → reconcile + release + record now
                    reconcileAndRelease(slot, bundle, full, wasCacheHit(servletResponse), routing.get(), ruleCount,
                            routing.servedProviderCredential());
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
                    CacheResult cached = cacheService.lookup(req, tenantId, cc, tempMode, ctxMode);
                    if (cached.hit()) {
                        setCacheHeaders(servletResponse, cached);
                        auditLogger.logResponse(req, cached.response(), 0);
                        // synchronous exit (cache hit) → reconcile + release + record (cost 0, no provider spend)
                        reconcileAndRelease(slot, bundle, cached.response(), true, null, ruleCount, null);
                        return streamReplayer.replay(cached.response());
                    }
                    setCacheHeaders(servletResponse, cached);
                }
                return buildSseEmitter(req, streamingCacheEnabled ? tenantId : null, cc, tempMode, ctxMode,
                        slot, ruleCount, bundle, allHeaders, routing, pipeline, directives, budgetGate,
                        servletResponse);
            }

            log.debug("sync request model={}", req.model());
            long start = System.currentTimeMillis();
            ChatCompletionResponse response;
            try {
                response = completeGuarded(req, tenantId, scopePath, cc, tempMode, ctxMode,
                        servletResponse, gOverride, allHeaders, routing, pipeline, directives, budgetGate,
                        gOutcome);
            } catch (RuntimeException e) {
                reportAttemptFailures(routing);   // REQ-S9-07: each FAILED arm, never a bystander
                throw e;                          // the admission catch below refunds and releases
            }
            long elapsed = System.currentTimeMillis() - start;
            auditLogger.logResponse(req, response, elapsed);
            reportAttemptFailures(routing);       // hops that failed before the serving arm
            reportReward(routing.get(), response, wasCacheHit(servletResponse), bundle);
            decorateServe(servletResponse, routing, snapshot, response.model(), response, outcome, bundle);
            boolean hit = wasCacheHit(servletResponse);       // a cache hit drew no provider tokens/cost
            BigDecimal cost = hit ? BigDecimal.ZERO : costOf(response);   // computed ONCE — counter = ledger = trace
            tagServing(tracing.currentSpan(), hit ? null : routing.get(), cost);
            ruleCount.reconcile(hit ? 0L : actualTokens(response), cost);   // real usage; zero on a hit
            // Recorded whether or not rate limiting ran (Redis-off runs auth without it) — usage
            // accounting must not depend on the budget backend. Same cost value as the reconcile above.
            // Arc G: the outbound key that served, read off the per-request Capture rather than
            // MDC - the same reason the trace id is read here rather than inside the @Async write.
            recordNewPathUsage(bundle, response, cost, hit, tracing.currentTraceId(),
                    routing.servedProviderCredential());
            recordGoldenSpend(hit ? null : routing.get(), response, cost, hit);   // O-5 $ signal
            // GR-2: disclose LAST — after audit/reward/accounting saw the un-augmented response, and
            // after the cache stored its copy (outcomes are per-request, never cached).
            emitGuardrailDisclosure(servletResponse, gOutcome);
            if (exposeGuardrailResultsInBody && !gOutcome.isEmpty()) {
                response = response.withGuardrailResults(gOutcome.view());   // opt-in body mirror (G-A)
            }
            if (slot != null) {
                slot.release();   // the synchronous SUCCESS exit; every throw releases in the admission catch
            }
            return response;
        } catch (RuntimeException | Error e) {
            abandonAdmission(slot, ruleCount);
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

    /** REQ-S2-06: A\* = ∅, two flavors. The API body stays coarse (D-S2-5); the per-level detail
     *  goes to the admin channel (WARN + the exhaustion counter — the alert surface this slice). */
    private dev.pointsman.gateway.exception.AllowSetExhaustedException allowSetExhausted(
            EffectiveAllowSet allowSet, String tenantId) {
        if (allowSet.intersectionEmpty()) {
            log.warn("[admin-alert] allowlist_intersection_empty for tenant {}: restricting levels "
                    + "{} share no model — fix the scope chain's allow-lists", tenantId,
                    allowSet.restrictingLevels());
            meters.counter("pointsman_allowset_exhausted_total", "cause", "intersection").increment();
            return dev.pointsman.gateway.exception.AllowSetExhaustedException.intersectionEmpty();
        }
        log.warn("[admin-alert] all_allowed_models_retired (zombie key) for tenant {}: {}",
                tenantId, allowSet.droppedRetired());
        meters.counter("pointsman_allowset_exhausted_total", "cause", "retired").increment();
        return dev.pointsman.gateway.exception.AllowSetExhaustedException.allRetired(allowSet.droppedRetired());
    }

    /**
     * Cache lookup → provider compute, with OUTPUT guardrails applied <em>inside</em> the compute (so the
     * cached/stored copy is already guarded — audit A-G2) and re-applied on a cache hit (in case rules
     * changed since it was stored). Returns the final response; throws {@link
     * dev.pointsman.gateway.guardrail.GuardrailViolationException} if an enforcing output guardrail blocks.
     */
    private ChatCompletionResponse completeGuarded(ChatCompletionRequest req, String tenantId,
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
                                                   GuardrailOutcome gOutcome) {
        CacheResult cached = cacheService.lookup(req, tenantId, cc, tempMode, ctxMode);
        if (cached.hit()) {
            setCacheHeaders(servletResponse, cached);
            return guardrailService.applyOutput(cached.response(), req, tenantId, scopePath, gOverride, gOutcome);
        }
        setCacheHeaders(servletResponse, cached);
        // Under single-flight coalescing only the LEADER runs this supplier — followers share the
        // leader's response and their capture stays empty (no decision was made for them, so no
        // reward), the same semantics the ThreadLocal had, now by explicit construction. (The GR-2
        // outcome is the leader's own; a follower's accumulator honestly reflects only ITS input walk.)
        return cacheService.computeWithSingleFlight(req, tenantId, cc, tempMode, ctxMode,
                () -> guardrailService.applyOutput(
                        router.complete(req, requestHeaders, routing, pipeline, directives, budgetGate),
                        req, tenantId, scopePath, gOverride, gOutcome));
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

    /**
     * S4: build the request-scoped {@link BudgetGate}. {@link BudgetGate#NONE} (filters nothing, reserves
     * nothing) unless there's an identity AND the counter store is live (the Redis script executor
     * present; the rules' cost verdict from {@code LimitRuleEngine} is the gate, carried by
     * {@code RequestBudgetGate} - the {@code BudgetDimension} bean this once keyed on is retired).
     * The tightest remaining balance is read once
     * here (best-effort, for the 402 body); the per-attempt reserve is the real gate (REQ-S4-02).
     */
    private BudgetGate buildBudgetGate(IdentityBundle bundle, Requirements requirements,
                                       RegistrySnapshot snapshot, ChatCompletionRequest request,
                                       dev.pointsman.gateway.ratelimit.LimitRuleEngine.Count ruleCount,
                                       ResolutionOutcome outcome,
                                       dev.pointsman.gateway.core.scope.ScopePath scopePath,
                                       String sessionHeader) {
        if (bundle == null) {
            return BudgetGate.NONE;                      // no identity → nothing to charge against
        }
        if (redisExecutor.getIfAvailable() == null) {
            return BudgetGate.NONE;                      // Redis off (dev / H2) → no budget enforcement
        }
        // The 402's remaining_balance is the rule counters' calendar-period remaining (mid-period:
        // what is left of the month); the ledger oracle backs the fail-closed posture and the
        // number when no cost rule spoke.
        dev.pointsman.gateway.ratelimit.BudgetOracle oracle = budgetOracle.getIfAvailable();
        java.util.Optional<BigDecimal> tightest = ruleCount.budgetRemaining().isPresent()
                ? ruleCount.budgetRemaining()
                : (oracle != null ? oracle.tightestRemaining(bundle, scopePath) : java.util.Optional.empty());
        // The model-keyed recheck consults the engine for any arm whose model differs from what
        // admission already resolved: a group's EVERY arm (admission saw null), and a Target's
        // LADDER HOPS (admission saw only the original model - a fallback arm's model-keyed
        // rules were never matched there). The admission model itself is skipped: reserved once.
        String admissionModel = outcome instanceof ResolutionOutcome.Target t ? t.modelId() : null;
        return new RequestBudgetGate(affordabilityFilter, meters, bundle, requirements, snapshot,
                tokenEstimator.promptEstimate(request), tokenEstimator.outputEstimate(request),
                tightest, tracing, ruleCount.costVerdict(), ruleCount.storeErrored(), oracle,
                limitRuleEngine, dev.pointsman.gateway.core.limit.RequestEndpoint.CHAT_COMPLETIONS,
                scopePath, admissionModel, sessionHeader);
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
            resp.setHeader("X-Provider-Model", response.providerModel());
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

    /** R3 error_penalty: report the FLOOR reward for a failed request's bandit decision. */
    private void reportFailureReward(RoutingOutcome outcome) {
        if (rewardReporter != null && outcome != null) {
            rewardReporter.reportFailure(outcome);
        }
    }

    private void reportReward(RoutingOutcome outcome,
                               ChatCompletionResponse response, boolean cacheHit, IdentityBundle bundle) {
        if (outcome == null) {
            return;
        }
        reportReward(outcome, System.currentTimeMillis() - outcome.callStartMs(), response, cacheHit, bundle);
    }

    /**
     * Overload that accepts a pre-computed latency (streaming path where elapsed is already known).
     */
    private void reportReward(RoutingOutcome outcome, long latencyMs,
                               ChatCompletionResponse response, boolean cacheHit, IdentityBundle bundle) {
        if (rewardReporter == null || outcome == null || outcome.decisionId() == null
                || cacheHit || response == null) {
            return;
        }
        // NEW-1: the OWNER of this decision is the key that made the request (null for anonymous) —
        // stored so late feedback can be verified against the submitter.
        java.util.UUID ownerKeyId = bundle == null ? null : bundle.keyId();
        rewardReporter.reportAsync(outcome, latencyMs, response.model(), response.usage(),
                (response.choices() != null && !response.choices().isEmpty())
                        ? response.choices().get(0).finishReason()
                        : null,
                ownerKeyId);
    }

    /** Whether the response was served from the semantic cache, read back from the {@code X-Cache} header. */
    private static boolean wasCacheHit(jakarta.servlet.http.HttpServletResponse servletResponse) {
        String header = servletResponse.getHeader("X-Cache");
        return header != null && header.startsWith("HIT");
    }

    // ── New rate-limit path helpers (active only when ApiKeyAuthentication is present) ──────────────

    /**
     * The one exit for a request that leaves admission by THROWING (finding 8.3): refund what was
     * only ever an estimate, keep what was deliberately spent.
     *
     * <p>{@code reconcile(0, ZERO)} moves the TOKENS and COST counters to the truth - nothing
     * reached a provider, so the truth is zero - and touches the REQUESTS counters not at all,
     * by construction ({@code LimitRuleEngine.Count#reconcile}: "Adjust tokens and cost to the
     * truth"; there is no request refund anywhere in the engine). That asymmetry is a ruling, not
     * an accident, and it is recorded twice: the engine's lifecycle ("requests cost one - attempts
     * burn only when the whole reservation fits", and in {@code attemptForModel}: "the request
     * burn on an attempted arm stands, consistent with admission's own posture") and the hardening
     * plan's N-3 race (docs/project/plans/five-axis-plan.md, 2c-tail: "RPM is burned for EVERY
     * attempt (the retry-storm defense) ... a released lease returns concurrency + TPM to
     * baseline while RPM stays burned"). A caller who is refused, blocked or errored has still
     * made a request; what they have not done is consume tokens or money. Anyone tempted to
     * refund the request count here is undoing the retry-storm defense, and should read N-3 first.
     *
     * <p>Both calls are idempotent (the engine's once-guard, the slot's), so an exit that already
     * reconciled before something later threw is not double-counted. Never throws.
     */
    private static void abandonAdmission(ConcurrencySlot slot,
                                         dev.pointsman.gateway.ratelimit.LimitRuleEngine.Count ruleCount) {
        ruleCount.reconcile(0, BigDecimal.ZERO);   // tokens and cost to the truth; the request burn stands
        if (slot != null) {
            slot.release();
        }
    }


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
            promptTokens = assembled.usage().promptTokens();
            completionTokens = assembled.usage().completionTokens();
        } else if (accumulator.hasContent()) {
            // The abort case, charged the way the budget charges it: chars/4 rather than free.
            promptTokens = (int) tokenEstimator.promptEstimate(request);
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

    /** Reconcile the rule counters to the response's real usage, release the concurrency slot, and write
     *  the durable usage row. Used on the synchronous exits (sync + replays); the
     *  streaming path uses {@code doFinally}. {@code outcome} (nullable — cache hits made no routing
     *  decision) feeds the server span's pointsman.provider.selected / pointsman.cost.usd enrichment. */
    private void reconcileAndRelease(ConcurrencySlot slot, IdentityBundle bundle,
                                     ChatCompletionResponse response, boolean cacheHit,
                                     RoutingOutcome outcome,
                                     dev.pointsman.gateway.ratelimit.LimitRuleEngine.Count ruleCount,
                                     java.util.UUID providerCredentialId) {
        // A cache hit drew no provider tokens/cost → no TPM/budget draw: reconcile to zero, refunding the
        // reserve. Matches the legacy path (UsageRecorder charges 0 for a hit) and keeps the live counter
        // in step with the ledger row (also 0), so the two never diverge on cache hits.
        long tokens = cacheHit ? 0L : actualTokens(response);
        BigDecimal cost = cacheHit ? BigDecimal.ZERO : costOf(response);   // computed ONCE — counter = ledger = trace
        tagServing(tracing.currentSpan(), cacheHit ? null : outcome, cost);
        ruleCount.reconcile(tokens, cost);
        if (slot != null) {
            slot.release();
        }
        recordNewPathUsage(bundle, response, cost, cacheHit, tracing.currentTraceId(),
                elapsedSinceReceipt(), providerCredentialId);
        recordGoldenSpend(cacheHit ? null : outcome, response, cost, cacheHit);   // O-5 $ signal
    }

    /** Persists the durable {@code usage_events} row for a new-path request (async, fail-safe). {@code cost}
     *  is the SAME value the budget counter was reconciled with — passed in, never recomputed — so the
     *  ledger oracle and the live counter agree by construction. {@code traceId} (null when tracing is off)
     *  is computed by the CALLER on the thread that still holds the span — the @Async recorder thread has
     *  no trace context. No-op on the legacy path (null bundle). */
    private void recordNewPathUsage(IdentityBundle bundle, ChatCompletionResponse response,
                                    BigDecimal cost, boolean cacheHit, String traceId,
                                    java.util.UUID providerCredentialId) {
        recordNewPathUsage(bundle, response, cost, cacheHit, traceId, elapsedSinceReceipt(),
                providerCredentialId);
    }

    /** The explicit-latency shape: the STREAMING path computes its latency from a receipt stamp
     *  captured on the request thread (see {@code receiptStartMs} in the emitter builder),
     *  because this write runs in doFinally on a Reactor thread where the request-bound
     *  ThreadLocal below is empty - the streamTraceId pattern applied to the timestamp. */
    private void recordNewPathUsage(IdentityBundle bundle, ChatCompletionResponse response,
                                    BigDecimal cost, boolean cacheHit, String traceId, Long latencyMs,
                                    java.util.UUID providerCredentialId) {
        if (bundle == null || response == null) {
            return;
        }
        usageRecorder.recordNewPath(bundle, response.model(), response.usage(), cost, cacheHit, traceId,
                latencyMs, providerCredentialId);
    }

    /** Phase A: the ledger's uniform latency - receipt (correlation-filter stamp) to now.
     *  Request-thread only: the ThreadLocal is empty on Reactor threads. */
    private Long elapsedSinceReceipt() {
        Long start = receiptStartMs();
        return start == null ? null : System.currentTimeMillis() - start;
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

    /** Per-model cost from the response's routed model + actual usage split. */
    private BigDecimal costOf(ChatCompletionResponse response) {
        if (response == null || response.usage() == null) {
            return BigDecimal.ZERO;
        }
        var usage = response.usage();
        String model = response.model();

        // Cache-aware pricing when the provider reported a breakdown. The components satisfy
        // uncached + read + write == prompt_tokens by construction (asserted in
        // PromptCacheUsageTest), so pricing them in three bands cannot double-count.
        //
        // THE DELIBERATE DIVERGENCE, and it will look like a bug to whoever finds it: for a request
        // that WROTE a cache entry, this ledgers the real, higher cost, while RewardComputer omits
        // the cost component entirely. Both are right. The ledger records what was spent; the
        // reward declines to teach the learner from a number whose payoff lands on later turns it
        // cannot see. See the matching note in RewardComputer.
        if (model != null && usage.uncachedPromptTokens() != null
                && modelRegistry.snapshot().isPriced(model)) {
            var entry = modelRegistry.snapshot().entry(model);
            cachePricingObserver.observe(model, usage, entry);
            return modelRegistry.snapshot().cost(model,
                    usage.uncachedPromptTokens(),
                    usage.cacheReadTokens()  == null ? 0 : usage.cacheReadTokens(),
                    usage.cacheWriteTokens() == null ? 0 : usage.cacheWriteTokens(),
                    usage.completionTokens());
        }
        return costOf(model, usage.promptTokens(), usage.completionTokens());
    }

    /** Cost in USD: the model's input/output rates from the registry snapshot ({@code RegistrySnapshot.cost},
     *  the models-table rows; {@code PricingProperties} is only the seed) when priced; otherwise the
     *  flat {@code price-per-1k-tokens} fallback over the total. A {@code 0} flat price yields {@code ZERO}
     *  for unlisted models (budget wired but not priced). */
    private BigDecimal costOf(String model, long promptTokens, long completionTokens) {
        if (model != null && modelRegistry.snapshot().isPriced(model)) {
            return modelRegistry.snapshot().cost(model, (int) promptTokens, (int) completionTokens);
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

    /** Compact requires(r) summary for the resolve span (closed vocabulary — never content). */
    private static String requiresSummary(Requirements r) {
        java.util.List<String> parts = new java.util.ArrayList<>();
        r.inputModalities().forEach(m -> parts.add(m.name().toLowerCase(Locale.ROOT)));
        if (r.tools()) {
            parts.add("tools");
        }
        if (r.structuredOutput()) {
            parts.add("structured_output");
        }
        if (r.streaming()) {
            parts.add("streaming");
        }
        return parts.isEmpty() ? "none" : String.join(",", parts);
    }

    /** |E(r)| as the resolve span sees it: a Target is a set of one; error shapes are empty. */
    private static int eligibleSize(ResolutionOutcome outcome) {
        return switch (outcome) {
            case ResolutionOutcome.Target t -> 1;
            case ResolutionOutcome.RouteSet rs -> rs.eligible().size();
            default -> 0;
        };
    }

    /**
     * Arc D step 4, the flip's PATH half. Flag off: the derivation, exactly as before. Flag
     * on: load the stored path from the credential's scope (V26) - two queries, and the only
     * way an authored deep scope reaches live traffic - with the derivation as the COUNTED
     * fallback: null scope (pre-flip L2 bundle, anonymous), unprojected scope row, or a load
     * error each degrade to the derivation under their own reason tag. Counted, never silent -
     * the flip doctrine, and step 5's delete is gated on this counter reading zero.
     */
    private dev.pointsman.gateway.core.scope.ScopePath resolveRequestPath(
            IdentityBundle bundle,
            dev.pointsman.gateway.core.shadow.ScopePathShadow.Derived derived) {
        dev.pointsman.gateway.core.scope.ScopePath derivedPath = derived == null ? null : derived.path();
        if (!treeDecides || bundle == null) {
            return derivedPath;
        }
        // Arc D2: the path RIDES THE BUNDLE, resolved once at bundle build - zero queries
        // here. A null (anonymous, pre-D2 L2 entry, unprojected scope, resolver error - the
        // resolver's warn log carries which) degrades to the derivation, counted under the
        // one reason left standing.
        if (bundle.resolvedPath() == null) {
            countPathFallback("no_resolved_path");
            return derivedPath;
        }
        io.micrometer.core.instrument.Counter.builder("pointsman.datapath.tree.decided")
                .tag("source", "stored").register(meters).increment();
        return bundle.resolvedPath();
    }

    private void countPathFallback(String reason) {
        io.micrometer.core.instrument.Counter.builder("pointsman.datapath.tree.fallback")
                .tag("reason", reason).register(meters).increment();
    }

    /**
     * Arc D step 4, the flip's ALLOW half. Flag off: the four-level calculator, exactly as
     * before. Flag on: the TREE composes - the same composition the shadow compared
     * (AllowSetShadow.compose; the shadow and the decider must be one composition or the
     * shadow proved nothing) - and the calculator's own post-processing applies to the result
     * (computeFromRaw: one successor expansion, one lifecycle filter, whichever side
     * composed). A projection gap on the path falls back to the calculator, counted per the
     * gapped level - absent data degrades to the old answer, never to a wrong one.
     */
    private EffectiveAllowSet effectiveAllowSet(IdentityBundle chain,
            dev.pointsman.gateway.core.scope.ScopePath scopePath, RegistrySnapshot snapshot) {
        if (!treeDecides || scopePath == null) {
            return allowSetCalculator.compute(chain, snapshot);
        }
        try {
            var composition = allowSetShadow.compose(chain, scopePath);
            if (composition.hasGap()) {
                io.micrometer.core.instrument.Counter.builder("pointsman.datapath.tree.fallback")
                        .tag("reason", "policy_gap").register(meters).increment();
                return allowSetCalculator.compute(chain, snapshot);
            }
            io.micrometer.core.instrument.Counter.builder("pointsman.datapath.tree.decided")
                    .tag("source", "tree_policy").register(meters).increment();
            boolean inherits = chain.successorInheritsAllowlist() != null
                    ? chain.successorInheritsAllowlist() : successorInheritsDefault();
            var effective = composition.effective();
            return allowSetCalculator.computeFromRaw(
                    effective.unrestricted() ? null : effective.value(),
                    effective.unrestricted() ? java.util.Set.of() : java.util.Set.of("tree"),
                    snapshot, inherits);
        } catch (RuntimeException e) {
            io.micrometer.core.instrument.Counter.builder("pointsman.datapath.tree.fallback")
                    .tag("reason", "error").register(meters).increment();
            return allowSetCalculator.compute(chain, snapshot);
        }
    }

    private boolean successorInheritsDefault() {
        return allowSetCalculator.successorInheritsDefault();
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

    /** A unique id for this request, used as the concurrency-gauge member (admit ↔ release). */
    private static String requestId() {
        return java.util.UUID.randomUUID().toString();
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
                                       jakarta.servlet.http.HttpServletResponse servletResponse) {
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
        StreamAccumulator accumulator = new StreamAccumulator();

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
        final java.util.concurrent.atomic.AtomicReference<BigDecimal> costOnComplete =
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

        Disposable subscription = streamFlux
                .doFinally(signalType -> {
                    // Fires exactly once on ON_COMPLETE (clean), ON_ERROR (provider), or CANCEL. A client
                    // socket abort → emitter terminal callback → subscription.dispose() → CANCEL propagates
                    // HERE, so the concurrency slot is released by the PRIMARY path, not the eviction backstop.
                    // On the clean path the onComplete callback already assembled the response and computed
                    // the cost (single evaluation — span tag, counter, ledger share it); on abort/error this
                    // computes the PARTIAL usage itself (no span enrichment: the span closed with the abort).
                    ChatCompletionResponse assembled = assembledOnComplete.get() != null
                            ? assembledOnComplete.get()
                            : (accumulator.hasContent() || accumulator.hasUsage()
                                    ? accumulator.toResponse() : null);
                    BigDecimal cost = costOnComplete.get() != null ? costOnComplete.get() : costOf(assembled);
                    long tokens = actualTokens(assembled);
                    // WHEN SETTLEMENT CANNOT HAPPEN, DO NOT REFUND. An empty stream is two different
                    // facts wearing the same face. If the provider completed and produced nothing,
                    // or the ladder never reached a provider at all, nothing was generated and the
                    // reservation must come back. But if a provider's stream was subscribed and
                    // then the client went away, or the stream broke before a chunk could be
                    // decoded, the vendor began inference and bills for it - and reconciling to
                    // zero there charged the tenant nothing for a request the vendor charged for.
                    // Settlement finding zero and settlement being impossible are not the same
                    // outcome, and only the first is a refund. The charge is the PROMPT estimate:
                    // certainly transmitted, conservative in the tenant's favour, and the same
                    // number the budget gate below already charges, so the three ledgers agree.
                    boolean unsettled = assembled == null
                            && signalType != reactor.core.publisher.SignalType.ON_COMPLETE
                            && routing.didStartProviderStream();
                    long unsettledPrompt = unsettled ? tokenEstimator.promptEstimate(request) : 0L;
                    if (unsettled) {
                        BigDecimal estimatedCost = costOf(request.model(), unsettledPrompt, 0L);
                        ruleCount.reconcile(unsettledPrompt, estimatedCost);
                        usageRecorder.recordUnsettled(bundle, request.model(), (int) unsettledPrompt,
                                estimatedCost, System.currentTimeMillis() - receiptMs, streamTraceId,
                                routing.servedProviderCredential());
                        log.warn("[stream] settlement unavailable for a served request ({}): the "
                                + "provider was generating and no usage arrived, so the prompt "
                                + "estimate stands charged rather than refunded", signalType);
                    } else {
                        ruleCount.reconcile(tokens, cost);   // real usage on complete; partial on abort/error
                    }
                    if (slot != null) {
                        slot.release();
                    }
                    // B-3: reconcile the SERVING attempt's budget with the real token tally. On a clean
                    // finish that's the provider's usage; on an abort with no provider usage, tally the
                    // partial stream locally (chars/4) so a truncated stream still charges — never free.
                    if (assembled != null && assembled.usage() != null) {
                        budgetGate.reconcileServing(assembled.usage().promptTokens(),
                                assembled.usage().completionTokens());
                    } else {
                        budgetGate.reconcileServing(tokenEstimator.promptEstimate(request),
                                accumulator.estimatedCompletionTokens());
                    }
                    if (assembled != null) {
                        recordNewPathUsage(bundle, assembled, cost, false, streamTraceId,
                                System.currentTimeMillis() - receiptMs,     // durable ledger write (async)
                                routing.servedProviderCredential());        // Arc G: the key that paid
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
                    
                })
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
                                accumulator.add(chunk);   // the tee: accounting always, cache when enabled
                                emitter.send(SseEmitter.event()
                                        .data(objectMapper.writeValueAsString(chunk)));
                            } catch (JsonProcessingException e) {
                                log.error("JSON serialisation error during SSE stream", e);
                                sendInBandErrorAndComplete(emitter, request, e);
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
                                reportAttemptFailures(routing);       // pre-first-byte hops (REQ-S9-07)
                                if (firstChunk.get()) {
                                    // Post-first-chunk failure: the SERVING arm failed mid-serve
                                    // (REQ-S9-05) — routing.get() holds it (re-recorded at first chunk).
                                    reportFailureReward(routing.get());
                                }
                                auditLogger.logError(request, "unknown", ex.getMessage());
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
                                    ChatCompletionResponse assembled = accumulator.toResponse();
                                    assembledOnComplete.set(assembled);
                                    costOnComplete.set(costOf(assembled));
                                    tagServing(serverSpan, routing.get(), costOnComplete.get());
                                }
                                emitter.send(SseEmitter.event().data("[DONE]"));
                                emitter.complete();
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
                                                cc, tempMode, ctxMode);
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
                                    reportReward(served, banditLatency, assembledOnComplete.get(), false, bundle);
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
    private void sendInBandErrorAndComplete(SseEmitter emitter, ChatCompletionRequest request,
                                            Throwable ex) {
        dev.pointsman.gateway.exception.GatewayException typed =
                ex instanceof dev.pointsman.gateway.exception.GatewayException ge
                        ? ge
                        : exceptionMapper.map("gateway", request.model(), ex);
        try {
            emitter.send(SseEmitter.event().data(objectMapper.writeValueAsString(
                    ErrorEnvelope.of(typed.getMessage(), typed.getErrorType(), null, typed.getCode()))));
            emitter.complete();   // error event delivered → clean termination, WITHOUT [DONE]
        } catch (Exception writeFailed) {
            log.debug("Could not write the in-band SSE error event (client likely gone): {}",
                    writeFailed.getMessage());
            emitter.completeWithError(ex);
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
