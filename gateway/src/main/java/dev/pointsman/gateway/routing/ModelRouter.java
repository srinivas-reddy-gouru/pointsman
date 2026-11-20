package dev.pointsman.gateway.routing;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.exception.ModelCapabilityException;
import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.exception.RateLimitException;
import dev.pointsman.gateway.observability.RequestCorrelationFilter;
import dev.pointsman.gateway.proxy.ProviderCallOutcome;
import dev.pointsman.gateway.ratelimit.BudgetGate;
import dev.pointsman.gateway.routing.CandidateResolver.ResolvedGroup;
import dev.pointsman.gateway.routing.strategy.PriorityStrategy;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RoutingContext;
import dev.pointsman.gateway.routing.strategy.RoutingDecision;
import dev.pointsman.gateway.routing.strategy.RoutingStrategyRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Routes a {@link ChatCompletionRequest} to the correct upstream provider and
 * executes a fallback chain when the primary provider fails.
 *
 * <h2>Routing</h2>
 * <p>ONE hardened path. A configured model group routes via the strategy ladder over its
 * candidate deployments; a concrete model is routed by the pinned registry snapshot, which
 * NAMES its provider ({@link #concreteRoute}) — every concrete-model request arrives with a
 * {@link PipelineContext} from Gate-1 resolution. The old provider-by-prefix selection
 * (a {@code RouterStrategy}/{@code StaticRulesRouter} that guessed the provider from the model
 * name, plus a {@code supports()} substitution that silently swapped an unrecognized id for the
 * provider's fallback model) is removed: the registry row is the routing truth.
 *
 * <h2>Fallback chain</h2>
 * <p>On provider failure the remaining providers form the availability tail — each with its
 * snapshot-configured fallback model ({@code pointsman.providers.*}) — navigated by the
 * {@link FallbackLadder}, with the {@link RouteFilterChain} keeping only in-contract candidates.
 * Non-retryable errors (context window exceeded, content policy, bad request) skip the fallback
 * chain — retrying with the same prompt at another provider would fail for the same reason.
 *
 * <h2>Resilience4j</h2>
 * <p>Each provider call is wrapped with a per-provider {@link CircuitBreaker} and
 * {@link Retry}. Instance names match {@link LlmProvider#name()} (e.g. {@code "openai"}).
 * If no named instance exists in the registry the library falls back to defaults.
 */
@Service
public class ModelRouter {

    @org.springframework.beans.factory.annotation.Value("${pointsman.ratelimit.budget.price-per-1k-tokens:0.0}")
    private java.math.BigDecimal fallbackTokenPrice = java.math.BigDecimal.ZERO;
    private dev.pointsman.gateway.tenancy.UsageJournal usageJournal;
    @org.springframework.beans.factory.annotation.Autowired
    public void setUsageJournal(dev.pointsman.gateway.tenancy.UsageJournal journal) { usageJournal = journal; }

    /** Successor of gb3: whether an OBSERVED provider error may be followed by another send (see {@link RepeatPolicy}).
     *  Production has no bean, so {@link RepeatPolicy#EVIDENCE_ONLY}: the provider's mapped error goes to the caller. */
    private RepeatPolicy repeatPolicy = RepeatPolicy.EVIDENCE_ONLY;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setRepeatPolicy(RepeatPolicy policy) { if (policy != null) repeatPolicy = policy; }

    /** V52: mint one physical send. Its id becomes the capture's attempt id, so the send that finally serves is
     *  the one the request row names. Journaled as UNKNOWN before the send when durable accounting is on, together
     *  with the request's own intent when this is its first send (one fsynced unit, one directory force: the
     *  29 October read-bypass investigation). Both are written after the breaker permitted the send, so a refused
     *  provider costs the journal nothing - the streaming path's order, now the sync path's too. */
    private dev.pointsman.gateway.tenancy.ProviderDispatch beginDispatch(PipelineContext pipeline, RouteCandidate candidate,
                                                                         RoutingOutcome.Capture capture, int rung, int attempt,
                                                                         boolean streaming) {
        java.util.UUID dispatchId = java.util.UUID.randomUUID();
        capture.physicalAttemptId(dispatchId);
        capture.servedProvider(candidate.providerName());   // N5: the deployment this send goes to, journal or not
        if (usageJournal == null || !usageJournal.enabled()) return null;
        java.util.UUID requestId = capture.requestIdentity().requestId();
        if (requestId == null) {
            meters.counter("gateway.usage.dispatch.unidentified").increment();
            return null;
        }
        dev.pointsman.gateway.identity.IdentityBundle bundle = pipeline == null ? null : pipeline.identity();
        dev.pointsman.gateway.tenancy.ProviderDispatch intent = new dev.pointsman.gateway.tenancy.ProviderDispatch(
                dispatchId, requestId, capture.nextDispatchSequence(), rung, attempt,
                bundle == null ? null : bundle.orgId(), bundle == null ? null : bundle.appId(),
                bundle == null ? null : bundle.userId(), bundle == null ? null : bundle.keyId(),
                candidate.providerName(), candidate.model(), capture.servedProviderCredential(), streaming,
                java.time.Instant.now(), null, dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.UNKNOWN,
                null, null, null, null, null, "UNKNOWN");
        usageJournal.beginRequestAndDispatch(bundle, capture.requestIdentity(), candidate.model(), candidate.providerName(), intent);
        return intent;
    }

    /** V52: the serving send, settled with the same usage and cost the budget reconcile charges. */
    private void settleServingDispatch(dev.pointsman.gateway.tenancy.ProviderDispatch intent, ChatCompletionResponse response,
                                       PipelineContext pipeline, boolean usageReported, String reportedModel) {
        if (intent == null) return;
        dev.pointsman.gateway.api.dto.Usage usage = response.usage();
        java.math.BigDecimal cost = usage == null ? null : dev.pointsman.gateway.tenancy.UsageCosts.cost(
                pipeline == null ? null : pipeline.snapshot(), response.model(), usage, fallbackTokenPrice);
        var outcome = usageReported ? dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.OBSERVED
                : dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.ESTIMATED;
        usageJournal.settleDispatch(intent.settled(outcome, 200, null,
                usage == null ? null : usage.promptTokens(), usage == null ? null : usage.completionTokens(),
                cost, outcome.name(), response.model(), reportedModel));
    }

    /**
     * PF-AO-1: the serving identities one physical attempt accepts, from the request's PINNED snapshot: the attempt
     * model's canonical id (the exact upstream request id) and the extras its row declares. Null without a pinned
     * snapshot (a caller outside admission), when no identity is checked.
     */
    static dev.pointsman.gateway.proxy.NativeUsageCapture.Expectation expectationFor(PipelineContext pipeline,
                                                                                     RouteCandidate candidate) {
        if (pipeline == null || pipeline.snapshot() == null || candidate == null) {
            return null;
        }
        var entry = pipeline.snapshot().models().get(candidate.model());
        java.util.Set<String> accepted = new java.util.LinkedHashSet<>();
        accepted.add(candidate.model());
        if (entry != null) {
            accepted.addAll(entry.acceptedResponseIds());
        }
        return new dev.pointsman.gateway.proxy.NativeUsageCapture.Expectation(accepted);
    }

    /** Per provider: the configured Retry's attempts, wait and backoff, repeating ONLY connect-phase failures. */
    private final java.util.concurrent.ConcurrentMap<String, Retry> connectOnlyRetries =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Decided 2026-09-14. The configured {@code retry-exceptions} (IOException, TimeoutException,
     * WebClientRequestException) never matched: every provider maps its failure to a GatewayException before this
     * Retry sees it, and Resilience4j matches the thrown class, not its cause, so the sync retry never ran. The
     * policy is now explicit and narrower: repeat a send only when it never left
     * ({@link dev.pointsman.gateway.exception.ConnectionFailure#nothingWasSent}). The class list is cleared so it
     * cannot OR a wider rule back in; attempts, wait and backoff stay the configured ones.
     */
    private Retry connectOnlyRetry(String providerName) {
        return connectOnlyRetries.computeIfAbsent(providerName, name -> Retry.of(name,
                io.github.resilience4j.retry.RetryConfig.from(retryRegistry.retry(name).getRetryConfig())
                        .retryExceptions()
                        // A gateway-side refusal (NotDispatchedException: no live key, an adapter that cannot be
                        // built) is also unsent, but it is decided here and would refuse identically on a repeat.
                        .retryOnException(t -> dev.pointsman.gateway.exception.ConnectionFailure.nothingWasSent(t)
                                && !SingleAttemptDispatch.refusedBeforeSending(t))
                        .build()));
    }

    /** V52: a send that left but whose usage was never observed - cancelled before its first chunk, or ended
     *  without one. Always UNKNOWN with null usage; {@code httpStatus} records a response that was seen. */
    private void settleUnobservedDispatch(dev.pointsman.gateway.tenancy.ProviderDispatch intent, RouteCandidate candidate,
                                          Integer httpStatus, String reason) {
        meters.counter("gateway.usage.dispatch.unknown", "provider", candidate.providerName()).increment();
        if (intent == null) return;
        usageJournal.settleDispatch(intent.settled(dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.UNKNOWN,
                httpStatus, reason, null, null, null, "UNKNOWN", null));
    }

    private static boolean carriesProviderResponse(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof org.springframework.web.client.RestClientResponseException
                    || t instanceof org.springframework.web.reactive.function.client.WebClientResponseException) {
                return true;
            }
            if (t.getCause() == t) break;
        }
        return false;
    }

    /** V52: a failed send. No answer observed (a timeout, an I/O failure, an unmapped escape) is UNKNOWN, may have
     *  been billed and is counted as exposure (decision A: never charged to budgets); an error the provider
     *  answered is ERROR_RESPONSE with its mapped status. Unknown usage stays null, never zero. */
    private dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome settleFailedDispatch(
            dev.pointsman.gateway.tenancy.ProviderDispatch intent, Throwable failure, RouteCandidate candidate) {
        ProviderCallOutcome classified = ProviderCallOutcome.classify(failure, candidate.providerName(), candidate.model());
        // V53, review of budget-recovery revision 4: a typed connect-phase failure proves the send never left. It is
        // NOT_SENT - no response, no usage, no billable exposure - not UNKNOWN, which means "may have been billed".
        boolean notSent = dev.pointsman.gateway.exception.ConnectionFailure.nothingWasSent(failure);
        // Successor of gb3: a provider HTTP error answer (>= 400) is an OBSERVED error, recorded ERROR_RESPONSE with the upstream
        // status even where the client library carries no status object (a synchronous 500 or 502 via Spring AI, a 408 or
        // 504 mapped to a timeout): it must stay distinguishable from an UNKNOWN delivery in the ledger and the response.
        boolean unknown = !notSent && !providerAnswered(failure) && (classified instanceof ProviderCallOutcome.Transient
                || (classified instanceof ProviderCallOutcome.UpstreamServerError(var cause, boolean unmapped) && unmapped)
                // The mapper's keyword pass ENDS in a BadGatewayException for text of unknown origin - a body
                // that failed to decode after a 200 lands there. Only a response the provider actually sent
                // (a status exception in the chain) makes a 5xx an error answer; anything else may have generated.
                || (failure instanceof dev.pointsman.gateway.exception.BadGatewayException && !carriesProviderResponse(failure)));
        if (notSent) {
            meters.counter("gateway.usage.dispatch.not_sent", "provider", candidate.providerName()).increment();
        } else if (unknown) {
            meters.counter("gateway.usage.dispatch.unknown", "provider", candidate.providerName()).increment();
        }
        var outcome = notSent ? dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.NOT_SENT
                : unknown ? dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.UNKNOWN
                : dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.ERROR_RESPONSE;
        // ERROR_RESPONSE records the HTTP outcome only. It is not evidence that the send was unbilled
        // (review of e8a52182); billing stays unknown for every send whose usage was not observed.
        // Ambiguous-send rule (13 Nov 2026): the outcome returned here is the ONE classification the ladder reads to
        // decide whether this request may be sent again - the same value the dispatch row records, journal or not.
        if (intent == null) return outcome;
        int upstream = dev.pointsman.gateway.exception.ProviderErrorSummary.upstreamStatus(failure);
        Integer status = notSent || unknown ? null : upstream >= 400 ? Integer.valueOf(upstream)
                : failure instanceof GatewayException ge ? Integer.valueOf(ge.getHttpStatus()) : null;
        usageJournal.settleDispatch(intent.settled(outcome, status, failure.getClass().getSimpleName(),
                null, null, null, "UNKNOWN", null));
        return outcome;
    }

    /**
     * Ambiguous-send rule (owner decision, 13 November 2026): when DELIVERY is unknown - the send left, or may have,
     * and no provider answer was observed - the request is not sent again: no hop to another rung or provider (the
     * same-provider Retry already repeats only sends proven never to have left). The caller gets a typed 502
     * upstream_outcome_unknown. See {@link #deliveryUnknown}.
     */
    /**
     * Delivery is unknown when the failed send is recorded UNKNOWN AND no provider HTTP ERROR answer was observed for it:
     * a reset or close with no answer, a reset after a 200 began (mid-body), a read or first-chunk timeout, or a body
     * that could not be read and carried no provider error status. A send recorded UNKNOWN for billing reasons although the provider ANSWERED with an HTTP error
     * status (a synchronous 500 or 502 reaches the router as a Spring AI exception without a status object, so V52
     * records it UNKNOWN: billing unknown) proves the provider received the request; its failover is the
     * error-answer behaviour, unchanged here, as for a streamed 500. Attempt 2 of this candidate stopped those too,
     * and 40 integration tests showed it ended every synchronous provider 500 in a 502 while a streamed 500 still
     * failed over.
     */
    static boolean deliveryUnknown(dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome recorded, Throwable failure) {
        return recorded == dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.UNKNOWN && !providerAnswered(failure);
    }

    /** A provider HTTP ERROR answer in the chain: an HTTP status of 400 or more, from a response exception's status object
     *  or read by {@link dev.pointsman.gateway.exception.ProviderErrorSummary#upstreamStatus} (the reader that fills the
     *  public details.upstream_status: Spring AI's "NNN - body", the Anthropic client's "Response exception, Status: [NNN").
     *  A 2xx status is NOT an answer here: a 200 whose body then broke (a reset mid-body reaches WebClient as a
     *  WebClientResponseException with status 200) means the provider received the request and may be generating, which
     *  is exactly the ambiguous send. Attempt 3 accepted typed carriers only (a streamed Anthropic 500 stopped); attempt 4
     *  accepted any response exception (a 200 broken mid-body failed over, duplicating provider work). */
    static boolean providerAnswered(Throwable failure) {
        for (Throwable t = failure; t != null; t = t.getCause()) {
            if (t instanceof org.springframework.web.client.RestClientResponseException r && r.getStatusCode().value() >= 400) {
                return true;
            }
            if (t instanceof org.springframework.web.reactive.function.client.WebClientResponseException w
                    && w.getStatusCode().value() >= 400) {
                return true;
            }
            if (t.getCause() == t) break;
        }
        return dev.pointsman.gateway.exception.ProviderErrorSummary.upstreamStatus(failure) >= 400;
    }

    /** The provider's own error, as mapped, for an observed error that is not sent again. */
    private RuntimeException surfaced(RouteCandidate candidate, ProviderCallOutcome callOutcome, Throwable failure) {
        meters.counter("gateway.routing.error_answer_surfaced", "provider", candidate.providerName()).increment();
        log.warn("[ladder] {} answered with an error; surfaced to the caller, not sent again: {}", candidate.id(),
                dev.pointsman.gateway.exception.ProviderErrorSummary.of(failure));
        return asRuntime(callOutcome.cause());
    }

    private dev.pointsman.gateway.exception.UpstreamOutcomeUnknownException outcomeUnknown(RouteCandidate candidate,
                                                                                           Throwable failure,
                                                                                           int rung) {
        meters.counter("gateway.routing.outcome_unknown_stopped", "provider", candidate.providerName()).increment();
        log.warn("[ladder] attempt {} ({}) outcome UNKNOWN: the provider may have received the request; not resent, "
                + "no fallback: {}", rung, candidate.id(), dev.pointsman.gateway.exception.ProviderErrorSummary.of(failure));
        return new dev.pointsman.gateway.exception.UpstreamOutcomeUnknownException(
                candidate.providerName(), candidate.model(), failure);
    }

    private static final Logger log = LoggerFactory.getLogger(ModelRouter.class);

    /** MDC key carrying the resolver's inferred provider family — a soft preference within a tier. */
    public static final String PREFERRED_PROVIDER = "pointsman-preferred-provider";

    /**
     * MDC key carrying the client's {@code X-Include-Reasoning: true} opt-in (the Portkey-style
     * strict-compliance escape hatch): providers with the {@code reasoningField} quirk pass
     * {@code reasoning_content} through to the client ONLY when this is set. Rides MDC like
     * {@link #PREFERRED_PROVIDER} — request-scoped, cleared by RequestCorrelationFilter, and
     * snapshot-propagated across the streaming pipeline (invariant #3).
     */
    public static final String INCLUDE_REASONING = "pointsman-include-reasoning";

    /** MDC key for the validated {@code X-Task-Type} hint (same transport as INCLUDE_REASONING:
     *  set by the controller on the request thread, read here at strategy-select time - which
     *  runs on the request thread for both serve paths - cleared by RequestCorrelationFilter). */
    public static final String TASK_TYPE = "pointsman-task-type";
    /** The caller-declared {@code X-Session-Id}, riding MDC to strategy-select exactly as
     *  TASK_TYPE and INCLUDE_REASONING do. Read on the REQUEST thread only. */
    public static final String SESSION_ID = "pointsman-session-id";

    /**
     * Arc G: the OUTBOUND provider credential selected for the attempt in flight. It rides MDC for
     * the same reason X-Include-Reasoning does - the adapter resolves its client on the request
     * thread, where MDC is populated, and threading a member through {@code LlmProvider} would
     * change the interface for the three code-backed beans that cannot use one.
     *
     * <p>Set immediately before each attempt and read back by {@code attemptBookkeeping}, so the
     * 429 or 402 cools the member that ACTUALLY served rather than the deployment. Per-attempt by
     * construction: the next rung overwrites it before its own call.
     */
    public static final String PROVIDER_CREDENTIAL = "pointsman-provider-credential";

    private final List<LlmProvider>       providers;
    private final CircuitBreakerRegistry  cbRegistry;
    private final RetryRegistry           retryRegistry;
    private final CandidateResolver       candidateResolver;
    private final RoutingStrategyRegistry strategyRegistry;
    private final DeploymentRegistry      deploymentRegistry;
    private final RouteFilterChain        filterChain;
    private final ProviderHealthRegistry  healthRegistry;
    private final CooldownCache           cooldownCache;
    /** Arc G: selects the outbound key for an attempt and owns the member-keyed cooldown. Set by
     *  the same setter pattern as the other optional collaborators, so every pre-pool fixture that
     *  constructs this router keeps working and keeps cooling deployments. */
    private ProviderCredentialPool credentialPool = ProviderCredentialPool.deploymentOnly();

    /** Conversation-to-provider memory. Advisory and fail-open: a unit fixture that never sets one
     *  gets a live instance whose map simply stays empty, and every group defaults to affinity off,
     *  so the absence is indistinguishable from the pre-affinity router. */
    private SessionAffinity sessionAffinity = new SessionAffinity();
    private final SemanticGroupRouter     semanticGroupRouter;   // null when no groups have descriptions
    /** R2 propensity log (nullable in unit fixtures): non-bandit decisions log here; the bandit
     *  logs its own (it alone holds the exact posterior snapshot it sampled from). */
    private final DecisionLogger decisionLogger;
    /** R5 bandit-as-advisor (nullable in unit fixtures): posterior-derived weights for flagged
     *  weighted-random groups, fail-static to the operator's weights. */
    private final dev.pointsman.gateway.routing.bandit.LearnedWeightsAdvisor learnedWeightsAdvisor;
    /** S9: THE fallback mechanism (subsumes the pre-slice chain + tier loops; V-13 ruling). */
    private final FallbackLadder fallbackLadder;
    /** REQ-S9-05: first-chunk stall deadline; a stream that never starts is a Transient. */
    @org.springframework.beans.factory.annotation.Value("${pointsman.fallback.stream-first-chunk-timeout-ms:10000}")
    private long streamFirstChunkTimeoutMs = 10_000;
    /** Phase B (decision C): every physical send carries its dispatch id upstream as
     *  {@code X-Pointsman-Dispatch-Id}. On by default; off sends no header on any path. */
    @org.springframework.beans.factory.annotation.Value("${pointsman.usage.dispatch-header.enabled:true}")
    private boolean dispatchHeaderEnabled = true;

    public long configuredFirstChunkTimeoutMs() { return streamFirstChunkTimeoutMs; }

    /** Test seam and runtime switch for {@link #dispatchHeaderEnabled}. */
    public void setDispatchHeaderEnabled(boolean enabled) {
        this.dispatchHeaderEnabled = enabled;
    }

    /** The id a send carries upstream: the send's own dispatch id, or none with the setting off. */
    private java.util.UUID wireDispatchId(RoutingOutcome.Capture capture) {
        return dispatchHeaderEnabled ? capture.physicalAttemptId() : null;
    }

    /** Row-backed providers (registry Phase 2); optional so the ctor (and its many tests) is untouched. */
    private volatile DynamicProviderSource dynamicProviders;

    /** The route-span seam (setter-injected like the dynamic source, so unit fixtures stay untouched;
     *  the default no-ops exactly like tracing-off production). */
    private volatile dev.pointsman.gateway.observability.GatewayTracing tracing =
            dev.pointsman.gateway.observability.GatewayTracing.disabled();

    public ModelRouter(List<LlmProvider> providers,
                       CircuitBreakerRegistry cbRegistry,
                       RetryRegistry retryRegistry,
                       CandidateResolver candidateResolver,
                       RoutingStrategyRegistry strategyRegistry,
                       DeploymentRegistry deploymentRegistry,
                       RouteFilterChain filterChain,
                       ProviderHealthRegistry healthRegistry,
                       CooldownCache cooldownCache,
                       SemanticGroupRouter semanticGroupRouter,
                       DecisionLogger decisionLogger,
                       // Bandit-gated bean (pointsman.bandit.enabled) — @Nullable so bandit-off
                       // contexts wire the router with the advisor simply absent (fail-static).
                       @org.springframework.lang.Nullable
                       dev.pointsman.gateway.routing.bandit.LearnedWeightsAdvisor learnedWeightsAdvisor,
                       FallbackLadder fallbackLadder) {
        this.providers           = providers;
        this.cbRegistry          = cbRegistry;
        this.retryRegistry       = retryRegistry;
        this.candidateResolver   = candidateResolver;
        this.strategyRegistry    = strategyRegistry;
        this.deploymentRegistry  = deploymentRegistry;
        this.filterChain         = filterChain;
        this.healthRegistry      = healthRegistry;
        this.cooldownCache       = cooldownCache;
        this.semanticGroupRouter = semanticGroupRouter;
        this.decisionLogger = decisionLogger;
        this.learnedWeightsAdvisor = learnedWeightsAdvisor;
        this.fallbackLadder = fallbackLadder;
        log.info("ModelRouter initialised with providers: {} | strategy ladder: {}",
                providers.stream().map(LlmProvider::name).toList(),
                strategyRegistry.getDefault().name());
    }

    // ── Public API ─────────────────────────────────────────────────────────────

    /**
     * Non-streaming entry point. Every request — a configured group <em>or</em> a concrete model —
     * resolves to a candidate set and runs the one pipeline: filter chain (constraint → budget →
     * health) → strategy selection → execute with per-candidate fallback.
     *
     * <p>HTTP request headers are forwarded for {@code when:} SpEL conditional routing.
     */
    public ChatCompletionResponse complete(ChatCompletionRequest request, Map<String, String> requestHeaders) {
        return complete(request, requestHeaders, new RoutingOutcome.Capture());
    }

    /**
     * Non-streaming entry point that also reports WHICH decision served the request: the router
     * records a {@link RoutingOutcome} into {@code outcome} at decision time, and the controller
     * reads decisionId/callStartMs off it for reward correlation — the explicit replacement for
     * the ThreadLocal side-channel {@code BanditStrategy} used to carry.
     */
    public ChatCompletionResponse complete(ChatCompletionRequest request, Map<String, String> requestHeaders,
                                           RoutingOutcome.Capture outcome) {
        return complete(request, requestHeaders, outcome, null);
    }

    /**
     * The PIPELINE entry point (Spine ①): {@code pipeline} carries the request's pinned snapshot,
     * A\*, requires(r), and the resolution outcome — {@code CapabilityFilter} narrows every
     * candidate set to E(r) with it, a {@code Target} outcome pins strategy freedom to that
     * model's deployments (inv. 10), and Gate 2 asserts each candidate pre-dispatch (inv. 8).
     */
    public ChatCompletionResponse complete(ChatCompletionRequest request, Map<String, String> requestHeaders,
                                           RoutingOutcome.Capture outcome, PipelineContext pipeline) {
        return complete(request, requestHeaders, outcome, pipeline, null);
    }

    /**
     * Slice ② (S9): the full entry point with the caller's {@link RouteDirectives}. The tier
     * loop that lived here ({@code routeAcrossTiers}: capability→escalate, budget→downgrade)
     * is SUBSUMED by the {@link FallbackLadder} (rungs 4–5 navigate the same group chain);
     * one fallback mechanism, per the V-13 ruling.
     */
    public ChatCompletionResponse complete(ChatCompletionRequest request, Map<String, String> requestHeaders,
                                           RoutingOutcome.Capture outcome, PipelineContext pipeline,
                                           dev.pointsman.gateway.api.RouteDirectives directives) {
        return complete(request, requestHeaders, outcome, pipeline, directives, BudgetGate.NONE);
    }

    /** Slice ③ (S4): the full entry point with the caller's per-attempt {@link BudgetGate} — the reserve
     *  is the gate, applied inside the ladder (budget moved out of the up-front admit). */
    public ChatCompletionResponse complete(ChatCompletionRequest request, Map<String, String> requestHeaders,
                                           RoutingOutcome.Capture outcome, PipelineContext pipeline,
                                           dev.pointsman.gateway.api.RouteDirectives directives,
                                           BudgetGate budgetGate) {
        BudgetGate gate = budgetGate == null ? BudgetGate.NONE : budgetGate;
        gate.refuseIfDecided();   // fast-refusal v6: a decided refusal reads no cooldown and picks no candidate
        ResolvedGroup group = resolveRoute(request.model(), requestHeaders, request, pipeline);
        return completeViaGroup(request, group, outcome, pipeline, directives, gate);
    }

    /** Overload for callers that don't have headers (e.g. tests, internal use). */
    public ChatCompletionResponse complete(ChatCompletionRequest request) {
        return complete(request, Map.of());
    }

    /**
     * Streaming entry point. Headers are forwarded for {@code when:} evaluation.
     */
    public Flux<ChatChunk> stream(ChatCompletionRequest request, Map<String, String> requestHeaders) {
        return stream(request, requestHeaders, new RoutingOutcome.Capture());
    }

    /** Streaming twin of the outcome-capturing entry point (see the non-streaming overload). */
    public Flux<ChatChunk> stream(ChatCompletionRequest request, Map<String, String> requestHeaders,
                                  RoutingOutcome.Capture outcome) {
        return stream(request, requestHeaders, outcome, null);
    }

    /** Streaming twin of the pipeline entry point. */
    public Flux<ChatChunk> stream(ChatCompletionRequest request, Map<String, String> requestHeaders,
                                  RoutingOutcome.Capture outcome, PipelineContext pipeline) {
        return stream(request, requestHeaders, outcome, pipeline, null);
    }

    /** Slice ② (S9): streaming with directives — the pre-first-byte ladder lives inside the Flux. */
    public Flux<ChatChunk> stream(ChatCompletionRequest request, Map<String, String> requestHeaders,
                                  RoutingOutcome.Capture outcome, PipelineContext pipeline,
                                  dev.pointsman.gateway.api.RouteDirectives directives) {
        return stream(request, requestHeaders, outcome, pipeline, directives, BudgetGate.NONE);
    }

    /** Slice ③ (S4): streaming with the per-attempt {@link BudgetGate}. */
    public Flux<ChatChunk> stream(ChatCompletionRequest request, Map<String, String> requestHeaders,
                                  RoutingOutcome.Capture outcome, PipelineContext pipeline,
                                  dev.pointsman.gateway.api.RouteDirectives directives, BudgetGate budgetGate) {
        BudgetGate gate = budgetGate == null ? BudgetGate.NONE : budgetGate;
        try {
            gate.refuseIfDecided();   // fast-refusal v6: as the sync twin; the Flux's error, where the first reserve put it
        } catch (RuntimeException decided) {
            return Flux.error(decided);
        }
        ResolvedGroup group = resolveRoute(request.model(), requestHeaders, request, pipeline);
        return streamViaGroup(request, group, outcome, pipeline, directives, gate);
    }

    /** Overload for callers without headers. */
    public Flux<ChatChunk> stream(ChatCompletionRequest request) {
        return stream(request, Map.of());
    }

    // ── Model-group routing (strategy ladder) ──────────────────────────────────

    /**
     * Routes via a configured model group: the group's strategy picks a primary candidate, then the
     * router executes it and falls back through the remaining candidates (in configured order) on a
     * retryable failure — the same error taxonomy as the legacy path ({@code isRetryable()}).
     */
    /**
     * The attempt loop (REQ-S9-02/04/06/07): strategy picks the primary; each failure is
     * CLASSIFIED ({@link ProviderCallOutcome}), bookkept (cooldown / drift / per-attempt arm
     * penalty snapshot), and walked to the next {@link FallbackLadder} hop — Gate 2 asserted
     * before EVERY dispatch. Exhaustion is the structured 503; a caller error fails fast with
     * its own typed contract (no ladder, no penalty).
     */
    private ChatCompletionResponse completeViaGroup(ChatCompletionRequest request, ResolvedGroup group,
                                                    RoutingOutcome.Capture outcome, PipelineContext pipeline,
                                                    dev.pointsman.gateway.api.RouteDirectives directives,
                                                    BudgetGate budgetGate) {
        dev.pointsman.gateway.api.RouteDirectives dirs =
                directives == null ? dev.pointsman.gateway.api.RouteDirectives.DEFAULTS : directives;
        Routed routed = routeWithCapabilityEscalation(request, group, outcome, pipeline, dirs, budgetGate);
        RoutingDecision decision = routed.decision();
        RoutingOutcome decided = routed.decided();
        log.info("[group '{}'] strategy={} chose {} (decisionId={})",
                request.model(), decision.strategy(), decision.candidate().id(), decision.decisionId());

        FallbackLadder.LadderState ladder =
                fallbackLadder.start(decision.candidate(), group.candidates().isEmpty()
                        ? group : new ResolvedGroup(group.name(), routed.candidates(),
                                group.strategyName(), group.downgradeTo(), group.description(),
                                group.learnedWeights(), group.sessionAffinity()),
                        pipeline, dirs, decision.constraint());
        outcome.ladder(ladder);
        RouteCandidate candidate = decision.candidate();
        boolean isTarget = isTargetOutcome(pipeline);
        Throwable lastFailure = null;
        while (true) {
            // O-1 (G-C): each ladder attempt is its OWN child span — a fallback trace shows the failed and
            // the serving attempt side by side, each wrapping Spring AI's provider span. try-with-resources
            // (not in()'s lambda) because the loop body's continue/return/throw must keep working verbatim;
            // with tracing off begin() returns the no-op handle and allocates nothing.
            try (dev.pointsman.gateway.observability.GatewayTracing.SpanHandle attempt = tracing.begin("provider.attempt")) {
            attempt.tag("pointsman.arm", candidate.id());
            attempt.tag("pointsman.fallback.rung", String.valueOf(ladder.attempts()));
            // O-2: the SemConv v1.37 provider name (gen_ai.system on Spring AI's span is the deprecated
            // predecessor); per-call scope here, distinct from the server-level pointsman.provider.selected.
            attempt.tag("gen_ai.provider.name", candidate.providerName());
            // Per-attempt budget reserve (REQ-S4-02/B-1): the RESERVE is the gate. A lost race is a
            // BudgetReserved rung; a Target never falls cross-model on budget (402 immediately).
            BudgetGate.Attempt budgetAttempt = budgetGate.reserve(candidate.model());
            // Model-keyed rule refused THIS ARM (the post-selection recheck): a pre-dispatch
            // elimination that advances the ladder - the BudgetReserved shape, never a penalty
            // (capacity/policy is not the arm's quality). Terminal when no arm remains: the
            // operator's own cap said no - 429 with the derived hint, or the budget grammar
            // when the crossing rule was a spend cap (the B-7 402-not-503 ruling, mirrored).
            BudgetGate.ModelLimit modelLimit = budgetAttempt.modelLimit();
            if (modelLimit != null) {
                ProviderCallOutcome moc = new ProviderCallOutcome.ModelRuleLimited(
                        candidate.model(), modelLimit.constraint(), modelLimit.retryAfterMillis());
                attempt.tag("pointsman.outcome", moc.label());
                attemptBookkeeping(moc, candidate, decided, outcome);
                Optional<RouteCandidate> modelHop = fallbackLadder.next(ladder, moc);
                if (modelHop.isEmpty()) {
                    throw modelRuleDenied(modelLimit, ladder, budgetGate);
                }
                candidate = modelHop.get();
                attempt.event("fallback.hop", "pointsman.fallback.to", candidate.id());
                continue;
            }
            if (!budgetAttempt.allowed()) {
                ladder.markBudgetEliminated();
                if (isTarget) {
                    throw budgetExhausted(ladder, budgetGate);
                }
                ProviderCallOutcome oc = new ProviderCallOutcome.BudgetReserved(candidate.model());
                attempt.tag("pointsman.outcome", oc.label());
                attemptBookkeeping(oc, candidate, decided, outcome);
                Optional<RouteCandidate> hop = fallbackLadder.next(ladder, oc);
                if (hop.isEmpty()) {
                    throw terminalError(ladder, dirs, lastFailure, budgetGate);
                }
                candidate = hop.get();
                attempt.event("fallback.hop", "pointsman.fallback.to", candidate.id());
                continue;
            }
            // Arc G + review 54 F3: ONE observation of the pool decides both whether this attempt may send and with
            // which key. Two observations (available() here, select() at the call) left a window in which the last
            // live member cooled and the adapter fell back to its default key.
            ProviderCredentialPool.Selection selection = credentialPool.choose(candidate, estimatedTokens(request));
            boolean poolExhausted = selection instanceof ProviderCredentialPool.Unavailable && credentialPool.pooled(candidate);
            // capacity (usable keys, all cooling) is skipped like a cooling deployment; configuration (no enabled key
            // with its secret present) enters dispatch and is refused there NOT_SENT, the A6 record for an unbuildable
            // client - in neither case does the adapter's default key stand in
            boolean poolCooling = poolExhausted && credentialPool.hasUsableMember(candidate);
            // Q04.13 (v1 qualification gate 4): a deployment still cooling from a provider's 429 is not sent to when
            // the ladder has a healthy alternative - see ProviderCallOutcome.CoolingDown. Without an alternative an
            // UNPOOLED deployment's attempt below is the probe, exactly as before (the cooldown is advisory), and a
            // consistency-pinned request always probes its model. A POOLED deployment with no usable key is never
            // probed: there is no key to probe with that is not cooling, disabled or gone, and the adapter's default
            // client would be one of those, sent silently (review 54 F3). Nothing is sent; the ladder walks on or ends.
            if (selection instanceof ProviderCredentialPool.Unavailable
                    && (poolExhausted || dirs == null || !dirs.consistency())) {
                ProviderCallOutcome coc = new ProviderCallOutcome.CoolingDown(candidate.id());
                Optional<RouteCandidate> coolHop = fallbackLadder.next(ladder, coc);
                if (coolHop.isPresent() || poolCooling) {
                    budgetAttempt.release();
                    attempt.tag("pointsman.outcome", coc.label());
                    attemptBookkeeping(coc, candidate, decided, outcome);
                    meters.counter(poolExhausted ? "gateway.routing.credential_pool_unavailable"
                            : "gateway.routing.cooling_skipped").increment();
                    if (coolHop.isEmpty()) {
                        clearCredential(outcome);
                        throw terminalError(ladder, dirs, lastFailure, budgetGate);
                    }
                    candidate = coolHop.get();
                    attempt.event("fallback.hop", "pointsman.fallback.to", candidate.id());
                    continue;
                }
            }
            LlmProvider provider = providerByName(candidate.providerName());
            // Arc G: the outbound key for THIS attempt, from the one observation above, on the request thread where
            // MDC is populated. The adapter reads it to choose its client and the bookkeeping below reads it to cool
            // the key that actually served.
            applyCredential(selection, outcome);
            String refusedUnsent = poolExhausted ? "no_live_credential" : null;
            ProviderCallOutcome callOutcome;
            // Ambiguous-send rule: the outcome of this attempt's last failed send (null when nothing was sent).
            java.util.concurrent.atomic.AtomicReference<dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome> lastFailedSend =
                    new java.util.concurrent.atomic.AtomicReference<>();
            if (provider == null) {
                budgetAttempt.release();
                log.warn("[ladder] candidate {} references unknown provider '{}' — advancing",
                        candidate.id(), candidate.providerName());
                callOutcome = ProviderCallOutcome.classify(
                        new RuntimeException("unknown provider '" + candidate.providerName() + "'"),
                        candidate.providerName(), candidate.model());
            } else {
                ChatCompletionRequest effective = effectiveRequest(request, candidate, pipeline);
                deploymentRegistry.started(candidate.id());
                long startNanos = System.nanoTime();
                boolean success = false;
                try {
                    gateTwo(candidate, pipeline);   // inv. 8 — per ATTEMPT (REQ-S9-06)
                    // V52: the request's intent is journaled with its first send's, inside resilientComplete, after
                    // the breaker permitted the send (one fsynced unit; a refused provider writes nothing).
                    java.util.concurrent.atomic.AtomicReference<dev.pointsman.gateway.tenancy.ProviderDispatch> servingDispatch =
                            new java.util.concurrent.atomic.AtomicReference<>();
                    ChatCompletionResponse response = resilientComplete(provider, effective, pipeline, candidate,
                            outcome, ladder.attempts(), servingDispatch, lastFailedSend, refusedUnsent);
                    boolean usageReported = response.usage() != null && !Boolean.TRUE.equals(response.usage().estimated());
                    if (response.usage() == null) {
                        response = response.withUsage(dev.pointsman.gateway.ratelimit.TokenEstimator.estimateUsage(
                                pipeline != null ? pipeline.requirements().contextFloor()
                                        : new dev.pointsman.gateway.ratelimit.TokenEstimator(4096).promptEstimate(effective), response));
                        // AO-R2: the native check distrusted this send but the SDK mapped no usage: still unverified
                        String nativeVerdict = outcome.servingIdentity() == null ? null : outcome.servingIdentity().unverified();
                        if (nativeVerdict != null) {
                            response = response.withUsage(response.usage().unverifiedBecause(nativeVerdict));
                        }
                    }
                    // Native usage trust, corrected by AO-R2 and N1 (trust completion, 20 Oct 2026): an untrusted provider
                    // usage is BOOKED at no less than admission reserved - counts AND this attempt's reserved money - for
                    // the dispatch row, the per-attempt budget reconcile and the outbound tally, which read `booked`. The
                    // response itself keeps the reinterpreted usage with its markers (what the client and the output
                    // guardrails see, as on the stream path); the controller books the same floor for the ledger row.
                    outcome.servingReservedCost(budgetAttempt.reservedCost());
                    ChatCompletionResponse booked = response.usage() != null && response.usage().untrusted()
                            ? response.withUsage(bookedUsage(response.usage(), outcome, pipeline, candidate.model(),
                                    budgetAttempt.reservedCost()))
                            : response;
                    settleServingDispatch(servingDispatch.get(), booked, pipeline, usageReported,
                            outcome.servingIdentity() == null ? null : outcome.servingIdentity().reported());
                    success = true;
                    if (response.usage() != null) {
                        // Arc G phase 4: tallied under the provider AND under the key that served.
                        // The provider total is what isAvailable and the usage strategy read; the
                        // member tally is what that key's own ceiling is measured against, and
                        // without this write the ceiling would never bind.
                        //
                        // THE STREAMING TWIN is ChatCompletionsController.recordOutboundForStream,
                        // and it has to be there: a stream's usage does not exist until the
                        // completion, which is the same reason B-3 defers the serving attempt's
                        // budget reconcile to the controller. Until that twin was written this was
                        // the ONLY writer, so every TPM ceiling counted synchronous traffic alone.
                        // If either site moves, move the other.
                        healthRegistry.recordOutbound(candidate.providerName(),
                                ProviderCredentialPool.tallyKey(selectedCredential(candidate)),
                                booked.usage().promptTokens(), booked.usage().completionTokens());
                    }
                    // Session affinity: remember the provider that ACTUALLY served, never the one
                    // decided. If the ladder fell over, the warm prefix is on the sibling - pinning
                    // the arm that just failed would send the next turn to a cold cache behind a
                    // fresh cooldown. Same rule as the reward's serving-arm attribution below.
                    //
                    // ONE off switch, not two: a null conversation key is the whole guard, and it
                    // is null exactly when decide() did not set it - affinity off for the group, or
                    // a request with no identifiable conversation. The streaming twin cannot see
                    // `group` at its serve point, so a second flag-check here would be a guard only
                    // one of the two paths could have, which is how the two quietly diverge.
                    sessionAffinity.pin(outcome.conversationKey(), candidate.providerName());
                    // Reward-attribution invariant: the reward lands on the arm that ACTUALLY served.
                    // RT-3 (REQ-S7-04): re-base the reward cost-baseline to the SERVING rung's candidates.
                    outcome.noteArm(candidate);
                    if (!candidate.id().equals(decided.armId())) {
                        outcome.record(decided.withArm(candidate.id(),
                                ladder.servingRungCandidateIds(candidate.id())));
                    }
                    // B-2/B-4: charge THIS attempt's actual cost, landing on its reserving window.
                    budgetAttempt.reconcile(promptTokensOf(booked), completionTokensOf(booked),
                            dev.pointsman.gateway.tenancy.UsageCosts.cost(pipeline == null ? null : pipeline.snapshot(),
                                    booked.model(), booked.usage(), fallbackTokenPrice));
                    attempt.tag("pointsman.served", "true");
                    // O-5 golden signal: the serving rung as a distribution (depth 1 = no fallback, 2+ =
                    // recovered by fallback). count-at-depth≥2 ÷ total = the fallback rate; the histogram
                    // = how deep. No labels — one bounded distribution. The differentiator's health.
                    meters.summary("gateway.fallback.rung_depth").record(ladder.attempts());
                    return response;
                } catch (dev.pointsman.gateway.exception.GateTwoBreachException breach) {
                    budgetAttempt.release();
                    attempt.error(breach);
                    throw breach;   // inv. 8: NEVER laddered — a gate breach is surfaced, not recovered
                } catch (Exception ex) {
                    if (ex instanceof dev.pointsman.gateway.tenancy.UsageJournal.JournalUnavailableException unavailable) {
                        budgetAttempt.release();
                        throw unavailable; // local refusal, not provider quality or a fallback opportunity
                    }
                    // V52: no per-rung request row for a failed sync attempt; the failed SEND was settled as a
                    // provider_dispatches record inside resilientComplete (decision B).
                    lastFailure = ex;
                    callOutcome = ProviderCallOutcome.classify(ex, candidate.providerName(), candidate.model());
                    // B-2: a failed attempt reports no usage → refund the estimate + count the unbilled
                    // failure (a provider that partially billed a failure is beyond the adapter contract).
                    budgetAttempt.reconcile(0L, 0L);
                    attempt.error(ex);
                    attempt.tag("pointsman.outcome", callOutcome.label());
                    log.warn("[ladder] attempt {} ({}) failed [{}]: {}", ladder.attempts(),
                            candidate.id(), callOutcome.label(),
                            dev.pointsman.gateway.exception.ProviderErrorSummary.of(ex));   // inv. 5: never the body
                } catch (Error error) {
                    // Never laddered (the process may be unhealthy), but never stranded either: the send was
                    // settled UNKNOWN inside resilientComplete, and this attempt's model reservation is released,
                    // as every failed sync attempt is (decision A). The controller's catch refunds admission.
                    budgetAttempt.release();
                    attempt.error(error);
                    throw error;
                } finally {
                    deploymentRegistry.finished(candidate.id(), millisSince(startNanos), success);
                }
            }
            attemptBookkeeping(callOutcome, candidate, decided, outcome);
            if (!callOutcome.advancesLadder()) {
                throw asRuntime(callOutcome.cause());   // caller error: typed 4xx passthrough
            }
            if (deliveryUnknown(lastFailedSend.get(), lastFailure)) {
                // Ambiguous-send rule: the send may have reached the provider. The attempt's estimate was refunded
                // above (reconcile 0/0), the controller's catch releases admission; no hop, no resend.
                attempt.tag("pointsman.fallback.stopped", "upstream_outcome_unknown");
                throw outcomeUnknown(candidate, lastFailure, ladder.attempts());
            }
            Optional<RouteCandidate> hop = fallbackLadder.next(ladder, callOutcome);
            if (lastFailedSend.get() == dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.ERROR_RESPONSE
                    && !repeatPolicy.permitsRepeat(candidate, hop.orElse(null), lastFailure)) {
                // Successor of gb3: the provider received the request and answered with an error. Without adapter
                // evidence of rejection before execution, or a qualified idempotency guarantee, it is not sent again.
                attempt.tag("pointsman.fallback.stopped", "provider_error_answer");
                throw surfaced(candidate, callOutcome, lastFailure);
            }
            if (hop.isEmpty()) {
                throw terminalError(ladder, dirs, lastFailure, budgetGate);
            }
            candidate = hop.get();
            attempt.event("fallback.hop", "pointsman.fallback.to", candidate.id());
            }   // end attempt span (O-1 G-C)
        }
    }

    /** REQ-S4-07 (B-7): 402 when a candidate was eliminated for BUDGET (a request more budget would
     *  satisfy), else the S9 availability 503. */
    private RuntimeException terminalError(FallbackLadder.LadderState ladder,
                                           dev.pointsman.gateway.api.RouteDirectives dirs,
                                           Throwable lastFailure, BudgetGate budgetGate) {
        return ladder.budgetEliminated()
                ? budgetExhausted(ladder, budgetGate)
                : exhausted(ladder, dirs, lastFailure);
    }

    private dev.pointsman.gateway.exception.BudgetExhaustedException budgetExhausted(
            FallbackLadder.LadderState ladder, BudgetGate budgetGate) {
        java.math.BigDecimal cheapest = budgetGate.cheapestEstCost(ladder.attemptedModels());
        java.math.BigDecimal remaining = budgetGate.remaining().orElse(null);
        // O-1 (G-B): the 402 is an instantaneous terminal decision — one event, at the single site every
        // budget-exhausted path funnels through (sync target, sync terminal, streaming terminal).
        tracing.eventCurrent("budget.exhausted",
                "pointsman.budget.cheapest_usd", cheapest == null ? null : cheapest.toPlainString(),
                "pointsman.budget.remaining_usd", remaining == null ? null : remaining.toPlainString());
        return dev.pointsman.gateway.exception.BudgetExhaustedException.of(cheapest, remaining);
    }

    private static boolean isTargetOutcome(PipelineContext pipeline) {
        return pipeline != null && pipeline.outcome() instanceof ResolutionOutcome.Target;
    }

    /** REQ-S7-02: is this concrete model DEPRECATED per the pinned snapshot (alias-resolved)? */
    private static boolean isDeprecated(dev.pointsman.gateway.registry.RegistrySnapshot snapshot, String model) {
        dev.pointsman.gateway.registry.RegistrySnapshot.ModelEntry e = snapshot.entry(model);
        return e != null && e.lifecycle() == dev.pointsman.gateway.registry.Lifecycle.DEPRECATED;
    }

    /**
     * AO-R2: the booking of an untrusted usage on this attempt - counts floored at the admitted amounts and money at
     * {@code reserved} (this attempt's reservation), or, when its gate reserved nothing, at the pinned full-rate price
     * of the admitted amounts for the attempt's model.
     */
    private dev.pointsman.gateway.api.dto.Usage bookedUsage(dev.pointsman.gateway.api.dto.Usage usage,
                                                            RoutingOutcome.Capture outcome, PipelineContext pipeline,
                                                            String model, java.math.BigDecimal reserved) {
        Long prompt = outcome.admittedPromptTokens();
        Long output = outcome.admittedOutputTokens();
        java.math.BigDecimal money = reserved;
        if (money == null && (prompt != null || output != null)) {
            long p = prompt == null ? 0L : prompt;
            long o = output == null ? 0L : output;
            money = dev.pointsman.gateway.tenancy.UsageCosts.cost(pipeline == null ? null : pipeline.snapshot(), model,
                    new dev.pointsman.gateway.api.dto.Usage((int) Math.min(Integer.MAX_VALUE, p),
                            (int) Math.min(Integer.MAX_VALUE, o), (int) Math.min(Integer.MAX_VALUE, p + o)),
                    fallbackTokenPrice);
        }
        return dev.pointsman.gateway.proxy.NativeUsageCapture.floorToAdmitted(usage, prompt, output, money);
    }

    private static long promptTokensOf(ChatCompletionResponse response) {
        return response.usage() != null ? response.usage().promptTokens() : 0L;
    }

    private static long completionTokensOf(ChatCompletionResponse response) {
        return response.usage() != null ? response.usage().completionTokens() : 0L;
    }

    /** Failure-side bookkeeping shared by both serve paths (REQ-S9-04/07). */
    private void attemptBookkeeping(ProviderCallOutcome callOutcome, RouteCandidate candidate,
                                    RoutingOutcome decided, RoutingOutcome.Capture outcome) {
        if (callOutcome.penalizesArm() && decided != null) {
            outcome.noteArm(candidate);
            outcome.recordFailedAttempt(decided.withArm(candidate.id()));   // REQ-S9-07
        }
        if (callOutcome.cooldownsProvider()) {
            // REQ-S7-03 cooled THIS deployment, not its provider siblings. Arc G narrows it one
            // level further: cool the MEMBER that served, not the deployment. Both a 429 and a 402
            // are facts about an ACCOUNT - one key's limit says nothing about another key's, and a
            // drained account says nothing about a funded one. A provider expressing no
            // credentials cools the deployment exactly as before (null member).
            // ...for as long as the provider asked, when it said (RetryAfterHint at the mapping
            // site); a provider that said nothing gets the configured default, exactly as before.
            credentialPool.cooldown(candidate.id(), selectedCredential(candidate),
                    callOutcome instanceof ProviderCallOutcome.RateLimited(GatewayException cause)
                            && cause instanceof RateLimitException limited
                            ? limited.retryAfter() : null);
        }
        if (callOutcome.emitsDriftEvent()) {
            meters.counter("gateway.registry.drift_suspect", "kind", callOutcome.label()).increment();
            log.warn("[registry-suspect] {} on {} — upstream disagrees with the snapshot's claim",
                    callOutcome.label(), candidate.id());
        }
        if (callOutcome instanceof ProviderCallOutcome.UpstreamServerError(var c, boolean unmapped)
                && unmapped) {
            meters.counter("gateway.provider.unmapped_errors").increment();
        }
    }

    /** The structured 503 (REQ-S9-02/03 exhaustion): mode-flavored, with the attempt path. */
    private dev.pointsman.gateway.exception.AllModelsUnavailableException exhausted(
            FallbackLadder.LadderState ladder, dev.pointsman.gateway.api.RouteDirectives dirs,
            Throwable lastFailure) {
        // The 503 tells the CALLER which models were attempted (X-Attempted-Models + error.details),
        // but until now nothing told the OPERATOR why the ladder ran out. On a real outage that is the
        // first question asked, and the answer was only reconstructable by correlating per-rung logs.
        // One WARN at the single point every exhaustion funnels through closes that gap.
        // WARN, not ERROR: an exhausted ladder is a real 503 but an EXPECTED shape when upstreams are
        // down — ERROR here would cry wolf through every provider outage.
        log.warn("[ladder-exhausted] every candidate failed — attempted={} deployments={} terminalCause={}",
                ladder.attemptedModels(), ladder.attemptedDeployments(), describeFailureChain(lastFailure));

        int retryAfter = fallbackLadder.retryAfterSeconds();
        return dirs.consistency()
                ? dev.pointsman.gateway.exception.AllModelsUnavailableException.consistency(
                        ladder.primary().model(), ladder.attemptedDeployments(), retryAfter, lastFailure)
                : dev.pointsman.gateway.exception.AllModelsUnavailableException.exhausted(
                        ladder.attemptedModels(), retryAfter, lastFailure);
    }

    /**
     * A one-line, bounded description of the terminal failure behind an exhausted ladder - the
     * {@link dev.pointsman.gateway.exception.ProviderErrorSummary}, the one chokepoint for provider
     * failures in logs. (This method used to print every GatewayException message verbatim on the
     * belief that those were fixed text; three of them append the provider's error body, which is
     * how a canary body reached the exhaustion line in the live probe of 9 October 2026.)
     */
    private static String describeFailureChain(Throwable failure) {
        return failure == null ? "none-recorded"
                : dev.pointsman.gateway.exception.ProviderErrorSummary.of(failure);
    }

    private static RuntimeException asRuntime(Throwable t) {
        return t instanceof RuntimeException re ? re : new RuntimeException(t);
    }

    /**
     * Campaign 73 (Review 72 F2): EVERY physical attempt of a request with a pinned snapshot is bound to it. A
     * binding-aware adapter serializes the pinned configuration or refuses before sending
     * ({@link AttemptBinding#CONFIGURATION_CHANGED}); any other adapter keeps its unbound contract. The binding is an
     * argument, not request-thread state, so a stream hop on a Reactor thread carries it exactly as the first attempt.
     */
    private static ChatCompletionResponse boundComplete(LlmProvider provider, ChatCompletionRequest req,
                                                        PipelineContext pipeline) {
        if (provider instanceof BindsGeneration bound && pipeline != null && pipeline.snapshot() != null) {
            return bound.complete(req, new AttemptBinding(pipeline.snapshot()));
        }
        return provider.complete(req);
    }

    private static Flux<ChatChunk> boundStream(LlmProvider provider, ChatCompletionRequest req, PipelineContext pipeline) {
        if (provider instanceof BindsGeneration bound && pipeline != null && pipeline.snapshot() != null) {
            return bound.stream(req, new AttemptBinding(pipeline.snapshot()));
        }
        return provider.stream(req);
    }

    /** Per-attempt effective request: the hop's model + the service_tier gate (REQ-S9-08):
     *  forwarded ONLY when the target model's record claims SERVICE_TIERS; stripped otherwise
     *  (incl. when there is no pipeline to verify against — conservative). */
    private ChatCompletionRequest effectiveRequest(ChatCompletionRequest request,
                                                   RouteCandidate candidate, PipelineContext pipeline) {
        ChatCompletionRequest effective = withModel(request, candidate.model());
        if (effective.maxTokens() == null && pipeline != null) {
            var entry = pipeline.snapshot().models().get(candidate.model());
            effective = effective.applyDefaultOutputCap(ContextFit.outputCap(null, pipeline.assumedOutputTokens(),
                    pipeline.requirements().contextFloor(), entry == null ? null : entry.contextWindow(),
                    entry == null ? null : entry.maxOutput()));
        }
        if (effective.serviceTier() == null) {
            return effective;
        }
        boolean supportsTiers = pipeline != null
                && pipeline.snapshot().models().get(candidate.model()) != null
                && pipeline.snapshot().models().get(candidate.model()).capabilityVector().features()
                        .contains(dev.pointsman.gateway.registry.CapabilityVector.Feature.SERVICE_TIERS);
        return supportsTiers ? effective : effective.withServiceTier(null);
    }

    /**
     * Streaming group route with the PRE-FIRST-BYTE ladder (REQ-S9-05): failures and first-chunk
     * stalls BEFORE any chunk was emitted walk the same {@link FallbackLadder}; once the first
     * chunk crosses this Flux, NO model switch — a later failure propagates downstream where the
     * controller emits the in-band SSE error event. Gate 2 asserts before every attempt's
     * subscribe (REQ-S9-06 — strictly pre-call: streams have no post-call recovery).
     */
    private Flux<ChatChunk> streamViaGroup(ChatCompletionRequest request, ResolvedGroup group,
                                           RoutingOutcome.Capture outcome, PipelineContext pipeline,
                                           dev.pointsman.gateway.api.RouteDirectives directives,
                                           BudgetGate budgetGate) {
        dev.pointsman.gateway.api.RouteDirectives dirs =
                directives == null ? dev.pointsman.gateway.api.RouteDirectives.DEFAULTS : directives;
        Routed routed = routeWithCapabilityEscalation(request, group, outcome, pipeline, dirs, budgetGate);
        RoutingDecision decision = routed.decision();
        RoutingOutcome decided = routed.decided();
        FallbackLadder.LadderState ladder =
                fallbackLadder.start(decision.candidate(), group, pipeline, dirs, decision.constraint());
        outcome.ladder(ladder);
        log.debug("[group '{}'] stream via {} (decisionId={})",
                request.model(), decision.candidate().id(), decision.decisionId());
        // The FIRST-CHUNK boundary flag, shared across attempts: once ANY attempt emitted a
        // chunk, the ladder is closed (headers + 200 are committed at the client).
        java.util.concurrent.atomic.AtomicBoolean firstChunkEmitted =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        // defer so the FIRST attempt's budget reserve fires at subscribe (not Flux assembly).
        return Flux.defer(() -> streamAttempt(request, decision.candidate(), decided, outcome, pipeline,
                dirs, ladder, firstChunkEmitted, null, budgetGate));
    }

    /** One streaming attempt; recurses (lazily, via defer) onto the next ladder hop on a
     *  pre-first-byte failure. */
    private Flux<ChatChunk> streamAttempt(ChatCompletionRequest request, RouteCandidate candidate,
                                          RoutingOutcome decided, RoutingOutcome.Capture outcome,
                                          PipelineContext pipeline,
                                          dev.pointsman.gateway.api.RouteDirectives dirs,
                                          FallbackLadder.LadderState ladder,
                                          java.util.concurrent.atomic.AtomicBoolean firstChunkEmitted,
                                          Throwable previousFailure, BudgetGate budgetGate) {
        // Per-attempt budget reserve (REQ-S4-02/B-1), at subscribe (this method is deferred).
        BudgetGate.Attempt budgetAttempt = budgetGate.reserve(candidate.model());
        // Model-keyed rule refused this arm: same elimination as the sync path, same terminal
        // honesty (429 / budget grammar) when no arm remains - see the sync twin's comment.
        BudgetGate.ModelLimit modelLimit = budgetAttempt.modelLimit();
        if (modelLimit != null) {
            ProviderCallOutcome moc = new ProviderCallOutcome.ModelRuleLimited(
                    candidate.model(), modelLimit.constraint(), modelLimit.retryAfterMillis());
            attemptBookkeeping(moc, candidate, decided, outcome);
            Optional<RouteCandidate> modelHop = fallbackLadder.next(ladder, moc);
            if (modelHop.isEmpty()) {
                return Flux.error(modelRuleDenied(modelLimit, ladder, budgetGate));
            }
            tracing.eventCurrent("fallback.hop",
                    "pointsman.fallback.from", candidate.id(),
                    "pointsman.fallback.to", modelHop.get().id(),
                    "pointsman.outcome", moc.label());
            return Flux.defer(() -> streamAttempt(request, modelHop.get(), decided, outcome,
                    pipeline, dirs, ladder, firstChunkEmitted, previousFailure, budgetGate));
        }
        if (!budgetAttempt.allowed()) {
            ladder.markBudgetEliminated();
            if (isTargetOutcome(pipeline)) {
                return Flux.error(budgetExhausted(ladder, budgetGate));
            }
            return hopOrFail(request, new ProviderCallOutcome.BudgetReserved(candidate.model()),
                    candidate, decided, outcome, pipeline, dirs, ladder, firstChunkEmitted,
                    previousFailure, budgetGate);
        }
        // Q04.13 + review 54 F3: the streaming twin of the sync skip, from the same ONE observation of the pool. A
        // cooling deployment is not sent to when the ladder has a healthy alternative (CoolingDown); otherwise an
        // unpooled attempt is the probe, and a pooled deployment with no usable key is never sent to at all.
        ProviderCredentialPool.Selection selection = credentialPool.choose(candidate, estimatedTokens(request));
        boolean poolExhausted = selection instanceof ProviderCredentialPool.Unavailable && credentialPool.pooled(candidate);
        boolean poolCooling = poolExhausted && credentialPool.hasUsableMember(candidate);   // see the sync twin
        if (selection instanceof ProviderCredentialPool.Unavailable
                && (poolExhausted || dirs == null || !dirs.consistency())) {
            ProviderCallOutcome coc = new ProviderCallOutcome.CoolingDown(candidate.id());
            Optional<RouteCandidate> coolHop = fallbackLadder.next(ladder, coc);
            if (coolHop.isPresent() || poolCooling) {
                budgetAttempt.release();
                attemptBookkeeping(coc, candidate, decided, outcome);
                meters.counter(poolExhausted ? "gateway.routing.credential_pool_unavailable"
                        : "gateway.routing.cooling_skipped").increment();
                if (coolHop.isEmpty()) {
                    clearCredential(outcome);
                    return Flux.error(terminalError(ladder, dirs, previousFailure, budgetGate));
                }
                tracing.eventCurrent("fallback.hop",
                        "pointsman.fallback.from", candidate.id(),
                        "pointsman.fallback.to", coolHop.get().id(),
                        "pointsman.outcome", coc.label());
                return Flux.defer(() -> streamAttempt(request, coolHop.get(), decided, outcome,
                        pipeline, dirs, ladder, firstChunkEmitted, previousFailure, budgetGate));
            }
        }
        LlmProvider provider = providerByName(candidate.providerName());
        // Arc G, the STREAMING half of the same selection. It has to happen here too: the adapter
        // resolves its entry on the request thread during Flux construction (the reasoning-quirk
        // comment there says so), and a 429 on a streamed attempt must cool the same key.
        applyCredential(selection, outcome);
        String refusedUnsent = poolExhausted ? "no_live_credential" : null;
        if (provider == null) {
            budgetAttempt.release();
            ProviderCallOutcome oc = ProviderCallOutcome.classify(
                    new RuntimeException("unknown provider '" + candidate.providerName() + "'"),
                    candidate.providerName(), candidate.model());
            return hopOrFail(request, oc, candidate, decided, outcome, pipeline, dirs, ladder,
                    firstChunkEmitted, previousFailure, budgetGate);
        }
        try {
            gateTwo(candidate, pipeline);   // inv. 8 — per attempt, strictly pre-subscribe
        } catch (dev.pointsman.gateway.exception.GateTwoBreachException breach) {
            budgetAttempt.release();
            return Flux.error(breach);      // never laddered (surfaced, not recovered)
        }
        CircuitBreaker cb = breakerFor(provider.name());
        AtomicLong startNanos = new AtomicLong();
        RouteCandidate attempt = candidate;
        var dispatchStarted = new java.util.concurrent.atomic.AtomicBoolean();
        var attemptDispatch = new java.util.concurrent.atomic.AtomicReference<dev.pointsman.gateway.tenancy.ProviderDispatch>();
        // Review of e8a52182: exactly ONE terminal path per attempt. Whichever comes first claims it - the first
        // chunk (the controller then owns the serving send), a pre-first-byte error (settled below), or, in
        // doFinally, a cancellation or a completion that never produced a chunk. Before this, the last two left
        // the dispatch as an intent until the next restart and the model reservation neither reconciled nor released.
        var attemptTerminal = new java.util.concurrent.atomic.AtomicBoolean();
        var attemptIdentity = new java.util.concurrent.atomic.AtomicReference<dev.pointsman.gateway.proxy.NativeUsageCapture.Expectation>();
        return Flux.defer(() -> {
                    // V52: the breaker operator below acquires permission BEFORE it subscribes here, so an open
                    // breaker never mints a dispatch. Streams have no Retry: one send per subscription.
                    attemptDispatch.set(beginDispatch(pipeline, attempt, outcome, ladder.attempts(), 1, true));
                    dispatchStarted.set(true);
                    if (refusedUnsent != null) {
                        // review 54 F3, the streaming twin: refused NOT_SENT before the provider's Flux exists
                        return Flux.<ChatChunk>error(new dev.pointsman.gateway.exception.ProviderUnavailableException(
                                provider.name(), attempt.model(), new SingleAttemptDispatch.NotDispatchedException(refusedUnsent)));
                    }
                    // Phase B: written on the provider's own Flux, so only this send's exchange carries it.
                    // PF-AO-1: the adapter's holder is created inside boundStream, on this thread, and reads this send's
                    // accepted identities (pinned); the stream's identity is checked on its native events.
                    dev.pointsman.gateway.proxy.NativeUsageCapture.Expectation expectation = expectationFor(pipeline, attempt);
                    attemptIdentity.set(expectation);
                    return dev.pointsman.gateway.proxy.DispatchHeader.withStream(wireDispatchId(outcome),
                            dev.pointsman.gateway.proxy.NativeUsageCapture.expecting(expectation,
                                    () -> boundStream(provider, effectiveRequest(request, attempt, pipeline), pipeline)));
                })
                .transform(CircuitBreakerOperator.of(cb))
                // First-chunk stall (REQ-S9-05): a deadline on the FIRST element only — later
                // inter-chunk gaps are the provider's pacing, not a stall.
                .timeout(reactor.core.publisher.Mono.delay(
                                java.time.Duration.ofMillis(streamFirstChunkTimeoutMs)),
                        chunk -> Flux.never())
                // Downstream emits through blocking SseEmitter and can fsync usage settlement.
                // Fallback also reserves counters and journals another dispatch. None may run
                // on the provider's shared Reactor I/O thread. Keep prefetch small so this
                // boundary does not turn a slow client into an unbounded chunk queue.
                .publishOn(reactor.core.scheduler.Schedulers.boundedElastic(), 1)
                .doOnSubscribe(s -> {
                    if (!dispatchStarted.get()) return;
                    deploymentRegistry.started(attempt.id());
                    startNanos.set(System.nanoTime());
                    // From here the vendor may be generating, and bills for it whether or not this
                    // gateway ever sees a token. The reconcile reads this to decide whether an empty
                    // stream is a refund or a charge.
                    outcome.providerStreamStarted(attempt.model());
                })
                .doOnNext(chunk -> {
                    if (firstChunkEmitted.compareAndSet(false, true)) {
                        // O-5: the serving rung for the streaming path too (same distribution as sync).
                        meters.summary("gateway.fallback.rung_depth").record(ladder.attempts());
                        // The serving arm is the one whose first chunk reached the client. Its budget
                        // reconcile DEFERS to stream completion (B-3): the controller has the tally.
                        outcome.noteArm(attempt);
                        if (!attempt.id().equals(decided.armId())) {
                            outcome.record(decided.withArm(attempt.id(),           // RT-3 (REQ-S7-04)
                                    ladder.servingRungCandidateIds(attempt.id())));
                        }
                        // Affinity's streaming half. The key is READ off the Capture, never
                        // re-derived: this lambda runs on a Reactor thread where MDC is empty, so a
                        // fresh derivation would silently lose the caller's session id and pin
                        // under a body-derived key instead. Null (affinity off, or an
                        // unidentifiable request) is a no-op inside pin().
                        sessionAffinity.pin(outcome.conversationKey(), attempt.providerName());
                        outcome.markPossiblyDelivered();   // a chunk arrived: the send certainly left
                        if (attemptTerminal.compareAndSet(false, true)) {
                            budgetAttempt.markServingDeferred();
                            outcome.servingReservedCost(budgetAttempt.reservedCost());   // AO-R2: the stream's booking floor
                            outcome.servingIdentity(attemptIdentity.get());               // PF-AO-1: its reported identity
                            outcome.servingDispatch(attemptDispatch.get());   // V52: the controller settles it at completion
                        }
                    }
                })
                .doOnComplete(() -> {
                    // The provider answered and ended without a single chunk (a first chunk would have claimed the
                    // attempt). Usage was never observed: the send is UNKNOWN (null usage, never zero), and the
                    // reservation goes to the controller's serving reconcile, which charges the prompt estimate its
                    // settlement_unavailable row records (D-A5 as revised). This runs BEFORE onComplete reaches the
                    // controller, whose doFinally reconciles; doFinally here would run after it and strand the reservation.
                    if (!dispatchStarted.get() || !attemptTerminal.compareAndSet(false, true)) return;
                    outcome.markPossiblyDelivered();   // the provider answered: the send left
                    settleUnobservedDispatch(attemptDispatch.get(), attempt, 200, null);
                    budgetAttempt.markServingDeferred();
                })
                .doFinally(signal -> {
                    if (dispatchStarted.get()) deploymentRegistry.finished(
                            attempt.id(), millisSince(startNanos.get()), signal == SignalType.ON_COMPLETE);
                    // What is left unclaimed here is a cancellation: an error was claimed in onErrorResume, a first
                    // chunk in doOnNext, an empty completion in doOnComplete. A cancel propagates upstream before the
                    // controller's own doFinally runs, so the hand-off below lands before its serving reconcile.
                    if (!attemptTerminal.compareAndSet(false, true)) return;
                    if (!dispatchStarted.get()) {
                        budgetAttempt.release();   // cancelled before anything was sent: nothing to charge
                        return;
                    }
                    // Cancelled after the send left and before any chunk: it may have generated.
                    outcome.markPossiblyDelivered();
                    settleUnobservedDispatch(attemptDispatch.get(), attempt, null, signal.name());
                    budgetAttempt.markServingDeferred();
                })
                .onErrorResume(ex -> {
                    if (!firstChunkEmitted.get() && !attemptTerminal.compareAndSet(false, true)) {
                        return Flux.error(ex);   // already claimed (cancelled): nothing left to settle here
                    }
                    if (ex instanceof dev.pointsman.gateway.tenancy.UsageJournal.JournalUnavailableException) {
                        budgetAttempt.release();
                        return Flux.error(ex);
                    }
                    if (firstChunkEmitted.get()) {
                        // Post-first-chunk: the boundary is closed. The controller's error callback owns
                        // the in-band event + the serving-arm penalty; budget reconciles via the deferred
                        // serving attempt at stream completion.
                        return Flux.error(ex);
                    }
                    budgetAttempt.release();   // pre-first-byte failure of THIS attempt → refund estimate
                    dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome sendOutcome = null;
                    if (dispatchStarted.get()) {   // a breaker refusal never dispatched: not a send, not exposure
                        if (!dev.pointsman.gateway.exception.ConnectionFailure.nothingWasSent(ex)) {
                            outcome.markPossiblyDelivered();   // anything but a proven refusal may have left
                        }
                        sendOutcome = settleFailedDispatch(attemptDispatch.get(),
                                ex, attempt);
                    }
                    ProviderCallOutcome oc = ProviderCallOutcome.classify(
                            ex, attempt.providerName(), attempt.model());
                    log.warn("[ladder/stream] attempt {} ({}) failed pre-first-byte [{}]: {}",
                            ladder.attempts(), attempt.id(), oc.label(),
                            dev.pointsman.gateway.exception.ProviderErrorSummary.of(ex));   // inv. 5: never the body
                    if (deliveryUnknown(sendOutcome, ex) && oc.advancesLadder()) {
                        // Ambiguous-send rule, the streaming twin: before the first event, no hop and no resend. The
                        // controller answers 502 upstream_outcome_unknown while the response is uncommitted, and
                        // releases the request's reservations (no tenant charge for the terminal UNKNOWN).
                        attemptBookkeeping(oc, attempt, decided, outcome);
                        outcome.markTerminalOutcomeUnknown();
                        return Flux.error(outcomeUnknown(attempt, ex, ladder.attempts()));
                    }
                    return hopOrFail(request, oc, attempt, decided, outcome, pipeline, dirs,
                            ladder, firstChunkEmitted, ex, budgetGate,
                            sendOutcome == dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome.ERROR_RESPONSE);
                });
    }

    /** Shared ladder-advance for the streaming path: bookkeeping → hop (deferred) or terminal error. */
    private Flux<ChatChunk> hopOrFail(ChatCompletionRequest request, ProviderCallOutcome oc,
                                      RouteCandidate failed, RoutingOutcome decided,
                                      RoutingOutcome.Capture outcome, PipelineContext pipeline,
                                      dev.pointsman.gateway.api.RouteDirectives dirs,
                                      FallbackLadder.LadderState ladder,
                                      java.util.concurrent.atomic.AtomicBoolean firstChunkEmitted,
                                      Throwable failure, BudgetGate budgetGate) {
        return hopOrFail(request, oc, failed, decided, outcome, pipeline, dirs, ladder, firstChunkEmitted, failure,
                budgetGate, false);
    }

    /** {@code observedError}: the failed attempt was a send the provider received and answered with an error. */
    private Flux<ChatChunk> hopOrFail(ChatCompletionRequest request, ProviderCallOutcome oc,
                                      RouteCandidate failed, RoutingOutcome decided,
                                      RoutingOutcome.Capture outcome, PipelineContext pipeline,
                                      dev.pointsman.gateway.api.RouteDirectives dirs,
                                      FallbackLadder.LadderState ladder,
                                      java.util.concurrent.atomic.AtomicBoolean firstChunkEmitted,
                                      Throwable failure, BudgetGate budgetGate, boolean observedError) {
        attemptBookkeeping(oc, failed, decided, outcome);
        if (!oc.advancesLadder()) {
            return Flux.error(asRuntime(oc.cause()));
        }
        Optional<RouteCandidate> hop = fallbackLadder.next(ladder, oc);
        if (observedError && !repeatPolicy.permitsRepeat(failed, hop.orElse(null), failure)) {
            return Flux.error(surfaced(failed, oc, failure));   // the streaming twin of the sync rule
        }
        if (hop.isEmpty()) {
            return Flux.error(terminalError(ladder, dirs, failure, budgetGate));
        }
        // O-1: the streaming pre-first-byte hop as a span EVENT (the reactive path keeps Spring AI's
        // per-attempt provider spans; the gateway marks the hop on whatever span the propagated context
        // makes current — no attempt-span scope juggling across reactive boundaries in this phase).
        tracing.eventCurrent("fallback.hop",
                "pointsman.fallback.from", failed.id(),
                "pointsman.fallback.to", hop.get().id(),
                "pointsman.outcome", oc.label());
        // V52: no per-rung request row for a failed stream attempt; its send was settled as a dispatch (decision B).
        return Flux.defer(() -> streamAttempt(request, hop.get(), decided, outcome, pipeline,
                dirs, ladder, firstChunkEmitted, failure, budgetGate));
    }

    /** A model-keyed rule exhausted every arm: the resource exists, the operator's cap said no -
     *  a 429 in the admission-refusal grammar with the derived hint, or the budget grammar (402)
     *  when the crossing rule was a spend cap. Never a 503. */
    private RuntimeException modelRuleDenied(BudgetGate.ModelLimit limit,
                                             FallbackLadder.LadderState ladder, BudgetGate budgetGate) {
        String constraint = limit.constraint() == null ? "rpm:model" : limit.constraint();
        if (constraint.startsWith("budget")) {
            return budgetExhausted(ladder, budgetGate);
        }
        String[] parts = constraint.split(":", 2);
        return new dev.pointsman.gateway.ratelimit.RateLimitDeniedException(
                parts[0], parts.length > 1 ? parts[1] : "model",
                0, Long.MAX_VALUE, limit.retryAfterMillis());
    }

    /** The routing decision's full result: the filtered candidate set, the strategy's decision,
     *  and the recorded outcome — everything both serve paths need after the route span closes. */
    private record Routed(List<RouteCandidate> candidates, RoutingDecision decision,
                          RoutingOutcome decided) { }

    /**
     * The one decision pipeline (filter chain → learned-weights advice → strategy selection →
     * outcome record → decision log), wrapped in the {@code route} span carrying strategy, chosen
     * arm, decision id, and provenance — the routing decision made visible in the waterfall. The
     * span covers only the DECISION; provider execution is a sibling under the server span.
     */
    /**
     * PRE-DECISION capability escalation — the one tier-loop semantic the ladder cannot own,
     * because no provider was called yet (nothing failed; the constraint filter emptied the
     * tier). Rung-4 logic applied before a primary exists: escalate up the configured chain,
     * bounded by the visited set. Reachable only on the LEGACY null-pipeline path — the Spine-①
     * resolver keeps incapable tiers out of E(r) before routing ever sees them. Post-failure
     * escalation rides the {@link FallbackLadder} exclusively (V-13: one fallback mechanism).
     */
    private Routed routeWithCapabilityEscalation(ChatCompletionRequest request, ResolvedGroup group,
                                                 RoutingOutcome.Capture outcome, PipelineContext pipeline,
                                                 dev.pointsman.gateway.api.RouteDirectives directives,
                                                 BudgetGate budgetGate) {
        Set<String> visited = new HashSet<>();
        visited.add(group.name());
        while (true) {
            try {
                return route(request, group, outcome, pipeline, directives, budgetGate);
            } catch (ModelCapabilityException capabilityGap) {
                if (dev.pointsman.gateway.routing.strategy.RoutingStrategies.QUALITY_GUARDED.equals(
                        dev.pointsman.gateway.routing.strategy.RoutingStrategies.canonical(group.strategyName()))) {
                    // A quality-guarded group never escalates to a neighbouring group: that group's strategy holds
                    // no quality boundary. The capability gap is the honest answer.
                    throw capabilityGap;
                }
                ResolvedGroup up = candidateResolver.escalationTarget(group.name()).orElse(null);
                if (up == null || !visited.add(up.name())) {
                    throw capabilityGap;
                }
                log.info("[tier '{}'] no capable candidate pre-decision → escalate up to '{}'",
                        group.name(), up.name());
                group = up;
            }
        }
    }

    private Routed route(ChatCompletionRequest request, ResolvedGroup group,
                         RoutingOutcome.Capture outcome, PipelineContext pipeline,
                         dev.pointsman.gateway.api.RouteDirectives directives, BudgetGate budgetGate) {
        return tracing.in("router.select", span -> {
            List<RouteCandidate> filtered =
                    filterChain.apply(group.candidates(),
                            new RouteContext(request, request.model(), pipeline, directives));
            // Intent fidelity (inv. 10): a Target outcome fixes the MODEL — the strategy (bandit
            // included) SELECTS only among that model's deployments; model-level freedom exists
            // only for RouteSet outcomes. Post-failure cross-model advance is the FallbackLadder
            // (S9) — never the strategy's own choice. Narrowing yields nothing (target's
            // deployments all filtered away) -> AVAILABILITY mode lets the full set stand;
            // CONSISTENCY mode refuses typed instead. Health state cannot be the cause under
            // consistency (HealthFilter exempts the pinned model - the attempt is the probe), so
            // an empty narrowing there means a CORRECTNESS filter (capability, budget) removed
            // every deployment: substituting would break the header's promise, attempting would
            // break the filter. This closes the pre-attempt half of the measured gap: 537 of 600
            // requests to a pinned model silently served by the tail, none preventable before.
            List<RouteCandidate> selectable = filtered;
            if (pipeline != null
                    && pipeline.outcome() instanceof ResolutionOutcome.Target(String modelId, var r, var d)) {
                List<RouteCandidate> ofTarget = filtered.stream()
                        .filter(c -> modelId.equals(c.model()))
                        .toList();
                if (!ofTarget.isEmpty()) {
                    selectable = ofTarget;
                } else if (directives != null && directives.consistency()) {
                    throw dev.pointsman.gateway.exception.AllModelsUnavailableException
                            .consistencyPreAttempt(modelId, fallbackLadder.retryAfterSeconds());
                }
            }
            // REQ-S4-01: reduce a RouteSet to the affordable subset, cheapest-first (best-effort; the
            // per-attempt reserve is the gate). A Target is not filtered — one price; unaffordable is an
            // honest 402 at reserve time. An empty affordable set leaves the full set (the reserve loop
            // then eliminates each for budget → terminal 402, B-7).
            List<RouteCandidate> affordable = budgetGate.filterAffordable(
                    selectable, isTargetOutcome(pipeline));
            if (!affordable.isEmpty()) {
                selectable = affordable;
            }
            // The refusal-memory narrowing: drop arms a model-keyed rule refused within its own
            // time-to-room, so the strategy stops re-picking an arm the gate will certainly
            // eliminate (a ModelRuleLimited never penalizes the posterior - correctly - so
            // eligibility is the ONLY channel that can stop the wasted pick). Advisory and
            // fail-open inside the gate; reserve() stays the sole enforcement point.
            selectable = budgetGate.filterRuleBlocked(selectable, isTargetOutcome(pipeline));
            // REQ-S9-09: preference is an ORDERING within E(r) — stable sort over the selectable
            // set (affects order-sensitive strategies; weighted/bandit sampling is unaffected;
            // never excludes, never widens).
            if (directives != null && directives.preferenceNonDefault() && pipeline != null) {
                selectable = selectable.stream()
                        .sorted(fallbackLadder.preferenceComparator(
                                directives.preference(), pipeline.snapshot()))
                        .toList();
            }
            // REQ-S7-02: stamp each candidate with its lifecycle deprecation from the pinned snapshot, so
            // the bandit deprioritizes (never excludes) a DEPRECATED deployment at SELECTION — a policy
            // weight on choice, never a reward term (REQ-S7-01). No snapshot → nothing stamped (ACTIVE).
            if (pipeline != null && pipeline.snapshot() != null) {
                dev.pointsman.gateway.registry.RegistrySnapshot snap = pipeline.snapshot();
                selectable = selectable.stream()
                        .map(c -> c.withDeprecated(isDeprecated(snap, c.model())))
                        .toList();
            }
            Advised advised = advise(group, request, selectable);
            List<RouteCandidate> candidates = advised.candidates();
            RoutingDecision decision = withAdvisedProvenance(
                    decide(request, group, candidates, outcome,
                            pipeline == null ? null : pipeline.snapshot()), advised);
            // learn-from-direct: observe - a request routed to ONE concrete model carries a permit-all scope so the
            // controller can teach every bandit group containing that model what it cost (never quality). Off: nothing
            // is attached and this path is byte for byte what it was.
            var direct = directLearning;
            if (group.concrete() && direct != null && direct.enabled() && decision.constraint() == null) {
                String hint = MDC.get(TASK_TYPE);
                decision = decision.withConstraint(new dev.pointsman.gateway.routing.bandit.DirectObservationScope(
                        currentTenant(),
                        hint != null ? hint : dev.pointsman.gateway.routing.bandit.TaskTypeClassifier.classify(request.messages()),
                        dev.pointsman.gateway.routing.bandit.TaskTypeClassifier.estimateTokens(request.messages())));
            }
            RoutingOutcome decided = RoutingOutcome.from(decision, System.currentTimeMillis(),
                    candidates.stream().map(RouteCandidate::id).toList());
            candidates.forEach(outcome::noteArm);
            outcome.noteArm(decision.candidate());
            outcome.record(decided);
            observe(group, candidates, decision, request);
            outcome.routeConstraint(decision.constraint());
            if (decision.constraint() != null) {
                outcome.constrainedRequestMessages(request.messages());
            }
            logDecision(decision, candidates);
            dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.strategy", decision.strategy());
            dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.arm", decision.candidate().id());
            dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.decision_id", decision.decisionId());
            dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.provenance", decided.provenance());
            dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.candidates",
                    Integer.toString(candidates.size()));
            // The chain sees the FULL filtered set (failure-fallback may cross models within E(r));
            // the decision above came from the intent-narrowed selectable set.
            return new Routed(filtered, decision, decided);
        });
    }

    /** R5 bandit-as-advisor: the effective candidates + the provenance of how they were chosen. */
    private record Advised(List<RouteCandidate> candidates, String provenance) { }

    /**
     * For a flagged weighted-random group, substitute posterior-derived weights (or fall back to
     * the operator's static weights — the degradation ladder). Unflagged groups pass through
     * untouched with null provenance: NO existing group's behavior changes (R5 acceptance 7).
     */
    private Advised advise(ResolvedGroup group, ChatCompletionRequest request,
                           List<RouteCandidate> candidates) {
        if (learnedWeightsAdvisor == null || !group.learnedWeights()
                || !dev.pointsman.gateway.routing.strategy.WeightedRandomStrategy.NAME.equals(group.strategyName())) {
            return new Advised(candidates, null);
        }
        // Through the advisor's seam, not string-built here: the key must carry the same reward
        // composition tag the samplers and the learner use, or this lookup silently misses.
        String samplingKey = learnedWeightsAdvisor.samplingKey(currentTenant(),
                dev.pointsman.gateway.routing.bandit.TaskTypeClassifier.classify(request.messages()));
        return learnedWeightsAdvisor.learnedCandidates(samplingKey, candidates)
                .map(learned -> new Advised(learned, "learned_weights"))
                .orElseGet(() -> new Advised(candidates, "static_weights"));
    }

    private static RoutingDecision withAdvisedProvenance(RoutingDecision decision, Advised advised) {
        if (advised.provenance() == null) {
            return decision;
        }
        return new RoutingDecision(decision.candidate(), decision.decisionId(),
                decision.strategy(), decision.samplingKey(), advised.provenance(), decision.context(),
                decision.constraint());
    }

    /** R2: log non-bandit decisions (the bandit logs its own, with its exact posterior snapshot). */
    private void logDecision(RoutingDecision decision, List<RouteCandidate> candidates) {
        if (decisionLogger != null && !RoutingOutcome.learned(decision)) {
            decisionLogger.logStatic(decision, candidates);   // learning strategies log their own
        }
    }

    /** Elapsed wall-clock milliseconds since a {@code System.nanoTime()} mark. */
    private static long millisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private LlmProvider providerByName(String name) {
        LlmProvider bean = providers.stream().filter(p -> p.name().equals(name)).findFirst().orElse(null);
        if (bean != null) {
            return bean;
        }
        // No code bean carries the name → a providers ROW may (registry Phase 2, openai_compatible).
        DynamicProviderSource source = dynamicProviders;
        return source == null ? null : source.forName(name).orElse(null);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDynamicProviderSource(DynamicProviderSource source) {
        this.dynamicProviders = source;
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setProviderCredentialPool(ProviderCredentialPool pool) {
        this.credentialPool = pool;
    }

    /** Decision-only observers (record after the fact; can change nothing). Empty unless one is configured. */
    private volatile List<DecisionObserver> observers = List.of();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDecisionObservers(List<DecisionObserver> observers) {
        this.observers = observers == null ? List.of() : List.copyOf(observers);
    }

    private void observe(ResolvedGroup group, List<RouteCandidate> candidates, RoutingDecision decision,
                         ChatCompletionRequest request) {
        for (DecisionObserver o : observers) {
            try {
                o.observe(group.name(), List.copyOf(candidates), decision, request, currentTenant(), MDC.get(TASK_TYPE));
            } catch (RuntimeException e) {
                meters.counter("pointsman.routing.observer_errors").increment();   // an observer never breaks routing
            }
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setSessionAffinity(SessionAffinity affinity) {
        this.sessionAffinity = affinity;
    }

    /**
     * The member chosen for the attempt about to run (one {@link ProviderCredentialPool#choose} observation),
     * recorded in MDC so the adapter builds its client from that key and {@code attemptBookkeeping} cools that key.
     * Cleared for an unpooled provider, which is the deployment-cooldown path. A pooled deployment with no usable
     * member never reaches here: the caller skipped it or ended the ladder (review 54 F3).
     */
    private void applyCredential(ProviderCredentialPool.Selection selection, RoutingOutcome.Capture outcome) {
        if (selection instanceof ProviderCredentialPool.Selected chosen) {
            MDC.put(PROVIDER_CREDENTIAL, chosen.member().id().toString());
            // Arc G phase 4: MDC is for the adapter, on this thread. The Capture is for the
            // LEDGER, which writes from a Reactor thread on the streaming path where the
            // ThreadLocal is gone. Both, because they are read from different places.
            if (outcome != null) {
                outcome.servedProviderCredential(chosen.member().id());
            }
        } else {
            clearCredential(outcome);
        }
    }

    private static void clearCredential(RoutingOutcome.Capture outcome) {
        MDC.remove(PROVIDER_CREDENTIAL);
        if (outcome != null) {
            outcome.servedProviderCredential(null);
        }
    }

    private static int estimatedTokens(ChatCompletionRequest request) {
        return request == null ? 1 : RequestProfile.of(request).estimatedTokens();
    }

    /** The member recorded by {@link #applyCredential} for this attempt, or null. */
    private dev.pointsman.gateway.registry.RegistrySnapshot.ProviderCredential selectedCredential(
            RouteCandidate candidate) {
        String id = MDC.get(PROVIDER_CREDENTIAL);
        if (id == null) {
            return null;
        }
        return credentialPool.liveOrKnownMember(candidate, id);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setGatewayTracing(dev.pointsman.gateway.observability.GatewayTracing tracing) {
        this.tracing = tracing;
    }

    /** Alert-metric registry for Gate-2 firings (setter-injected like tracing; unit fixtures keep
     *  a local SimpleMeterRegistry). */
    private volatile io.micrometer.core.instrument.MeterRegistry meters =
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setMeterRegistry(io.micrometer.core.instrument.MeterRegistry meters) {
        this.meters = meters;
    }

    /**
     * GATE 2 (design stage 8, inv. 8): {@code assert candidate ∈ A* ∧ lifecycle ≠ RETIRED ∧
     * satisfies(requires(r))} immediately before the upstream call — one snapshot lookup via the
     * SAME predicate the E(r) filter uses. Gate 1 constructs the universe, so a firing means a
     * routing bug escaped it (a strategy inventing a candidate, a chain built outside the
     * filters): respond 500 + the {@code invariant_breach} alert metric — never a silent
     * re-route. Skipped only when no pipeline context exists (non-HTTP unit callers; the HTTP
     * pipeline always supplies it).
     */
    private void gateTwo(RouteCandidate candidate, PipelineContext pipeline) {
        if (pipeline == null) {
            return;
        }
        String violation = pipeline.violation(candidate.model());
        if (violation != null) {
            meters.counter("gateway.invariant_breach").increment();
            log.error("GATE 2 FIRED — candidate '{}' reached dispatch but {} (requested='{}'). "
                            + "A routing bug escaped Gate 1; refusing the request.",
                    candidate.id(), violation,
                    pipeline.outcome() == null ? "?" : pipeline.outcome().disclosure().requested());
            throw new dev.pointsman.gateway.exception.GateTwoBreachException(candidate.id(), violation);
        }
    }

    /** Learning from direct (concrete-model) requests; absent or off = no observation scope is attached. */
    private volatile dev.pointsman.gateway.routing.bandit.DirectRequestLearning directLearning;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setDirectLearning(dev.pointsman.gateway.routing.bandit.DirectRequestLearning directLearning) {
        this.directLearning = directLearning;
    }

    /** The tenant for the current request from the MDC ({@code "_anon"} when auth is disabled). */
    private static String currentTenant() {
        return MDC.get(RequestCorrelationFilter.MDC_TENANT_ID);
    }

    /**
     * Chooses a candidate. Soft <b>family preference</b> first: when an unknown model entered this tier,
     * the resolver recorded its inferred provider family (e.g. {@code gpt-9-ultra} → {@code openai}); if a
     * candidate from that family survived the filters, prefer it so the request stays in-family. Otherwise
     * the tier's configured strategy decides.
     */
    private RoutingDecision decide(ChatCompletionRequest request, ResolvedGroup group,
                                   List<RouteCandidate> candidates, RoutingOutcome.Capture outcome,
                                   dev.pointsman.gateway.registry.RegistrySnapshot pinnedRegistry) {
        if (candidates.isEmpty()) {
            // THE one entry to strategy selection. Every strategy reads candidates.get(0) or sizes a random draw
            // by the list, so an empty set reaching one was an index error mapped to a 502. Filters refuse an
            // emptied set themselves; this keeps any set that still arrives empty (a group with no candidates) a
            // typed refusal, which a tier may escalate past like any other capability gap.
            throw new dev.pointsman.gateway.exception.ModelCapabilityException("eligibility for this request",
                    group.name());
        }
        // Looked up early only when it resolves WITHOUT side effects (a registered name, or the default): a
        // flag-gated name whose bean is absent keeps its WARN on the strategy path below, exactly as before.
        String configuredName = group.strategyName();
        dev.pointsman.gateway.routing.strategy.RoutingStrategy early =
                configuredName == null || configuredName.isBlank() ? strategyRegistry.getDefault()
                        : strategyRegistry.registeredNames().contains(
                                dev.pointsman.gateway.routing.strategy.RoutingStrategies.canonical(configuredName))
                                ? strategyRegistry.get(configuredName) : null;
        // A constraining strategy (quality-guarded) fixes the request's destination boundary FIRST, so the two
        // shortcuts below - family preference and session affinity, which decide before any strategy runs - can
        // only keep a candidate the boundary permits, and every decision they make carries it to the ladder.
        // Any other strategy: no constraint, and `permitted` is `candidates` itself, byte for byte.
        dev.pointsman.gateway.routing.strategy.RouteConstraint constraint = null;
        List<RouteCandidate> permitted = candidates;
        dev.pointsman.gateway.routing.jev.JevAssessment.Memo constrainedMemo = null;
        if (early instanceof dev.pointsman.gateway.routing.strategy.ConstrainingStrategy constraining) {
            // The same request-owned memo the Jev strategy uses: a profile whose task comes from Jev classifies ONCE
            // per request (constraintFor and select share it), and a request declaring tools is skipped, not guessed.
            constrainedMemo = outcome != null ? outcome.jevMemo() : new dev.pointsman.gateway.routing.jev.JevAssessment.Memo();
            if (request.tools() != null && !request.tools().isEmpty()) {
                constrainedMemo.resolveSkip(dev.pointsman.gateway.routing.jev.JevReason.TOOLS_DECLARED);
            }
            constraint = constraining.constraintFor(RoutingContext.of(request.model(), currentTenant(),
                    request.messages(), MDC.get(TASK_TYPE), group.name(), constrainedMemo, pinnedRegistry), candidates);
            dev.pointsman.gateway.routing.strategy.RouteConstraint boundary = constraint;
            permitted = candidates.stream().filter(boundary::permits).toList();
        }
        String preferred = MDC.get(PREFERRED_PROVIDER);
        if (preferred != null && !preferred.isBlank()) {
            RouteCandidate match = permitted.stream()
                    .filter(c -> preferred.equals(c.providerName()))
                    .findFirst().orElse(null);
            if (match != null) {
                return RoutingDecision.of(match, "family-preference").withConstraint(constraint);
            }
        }
        // Session affinity, the WRAPPER: it does not choose between candidates, it decides whether
        // the strategy runs at all. A conversation already talking to a provider stays there so the
        // PROVIDER's prompt cache hits; anything else falls through to the configured rung, which
        // is why affinity composes with every one of them rather than being another rung itself.
        //
        // The pin is consulted against `candidates`, which the filter chain has ALREADY narrowed.
        // That is the whole safety argument: a pinned provider that is cooled, breaker-open,
        // capability-filtered or over its model-keyed rule is simply not in this list, so affinity
        // cannot resurrect it. Affinity never asks about availability because it never can.
        if (group.sessionAffinity()) {
            String key = sessionAffinity.keyFor(request, currentTenant(), MDC.get(SESSION_ID));
            if (outcome != null) {
                outcome.conversationKey(key);   // derived once, here, on the request thread
            }
            String pinned = sessionAffinity.pinnedProvider(key);
            if (pinned != null) {
                RouteCandidate kept = permitted.stream()
                        .filter(c -> pinned.equals(c.providerName()))
                        .findFirst().orElse(null);
                if (kept != null) {
                    meters.counter("pointsman.affinity.kept", "group", group.name()).increment();
                    // Labelled like family-preference, and for the same reason: a decision the
                    // strategy did not make must not masquerade as one it did. The label keeps it
                    // out of the learning branch in logDecision, out of RoutingOutcome's
                    // reward-correlatable set, and on the deterministic 1.0 propensity branch.
                    return RoutingDecision.of(kept, AFFINITY_STRATEGY).withConstraint(constraint);
                }
                if (constraint != null && candidates.stream().anyMatch(c -> pinned.equals(c.providerName()))) {
                    // The pinned provider is eligible and healthy but outside the boundary (a revoked or never
                    // qualified model): affinity yields, visibly, rather than carrying traffic across it.
                    meters.counter("pointsman.quality.affinity_refused").increment();
                }
                meters.counter("pointsman.affinity.yielded", "group", group.name()).increment();
            }
        }
        var strategy = early != null ? early : strategyRegistry.get(group.strategyName());
        // Classification eligibility is decided HERE, where the whole request is visible, and
        // handed to the strategy as a settled memo rather than as a null in place of the messages.
        // The task-v1 question carries no tool definitions, so a request that declares tools would
        // be classified on a partial conversation: it is skipped with its own reason. The memo is
        // request-owned (one remote call across every tier this request is decided for); with no
        // capture to own it, a per-decision memo still keeps the skip explicit.
        dev.pointsman.gateway.routing.jev.JevAssessment.Memo jevMemo = constrainedMemo;
        if (dev.pointsman.gateway.routing.jev.JevStrategy.NAME.equals(strategy.name())) {
            jevMemo = outcome != null ? outcome.jevMemo() : new dev.pointsman.gateway.routing.jev.JevAssessment.Memo();
            if (request.tools() != null && !request.tools().isEmpty()) {
                jevMemo.resolveSkip(dev.pointsman.gateway.routing.jev.JevReason.TOOLS_DECLARED);
            }
        }
        RoutingContext context = RoutingContext.of(request.model(), currentTenant(),
                request.messages(), MDC.get(TASK_TYPE), group.name(), jevMemo, pinnedRegistry);
        // A constraining strategy chooses within the boundary computed above - the one the shortcuts and the ladder
        // use - so one request is judged by one policy identity (review 17 Oct 2026, F1).
        RoutingDecision chosen = constraint != null
                && strategy instanceof dev.pointsman.gateway.routing.strategy.ConstrainingStrategy within
                ? within.selectWithin(context, candidates, constraint)
                : strategy.select(context, candidates);
        if (constraint != null && chosen.constraint() == null) {
            chosen = chosen.withConstraint(constraint);
        }
        return chosen;
    }

    /** The label a pinned decision carries. Not a registered strategy and deliberately not in the
     *  {@code RoutingStrategies} vocabulary: that set validates what an operator may CONFIGURE, and
     *  affinity is a per-group boolean rather than a rung anyone can name. */
    static final String AFFINITY_STRATEGY = "session-affinity";



    /**
     * Resolves any requested model to a routable candidate set.
     *
     * <ol>
     *   <li>Try exact group match, evaluating the group's {@code when:} SpEL condition.</li>
     *   <li>If model is blank and {@link SemanticGroupRouter} is wired, try semantic group selection.</li>
     *   <li>Fall through to provider-by-rules ({@link #concreteRoute}).</li>
     * </ol>
     */
    private ResolvedGroup resolveRoute(String model, Map<String, String> headers,
                                       ChatCompletionRequest request, PipelineContext pipeline) {
        String tenantId = currentTenant();

        // 1. Exact group match (with when: evaluation when headers are present)
        Optional<CandidateResolver.ResolvedGroup> group = (headers == null || headers.isEmpty())
                ? candidateResolver.resolve(model)
                : candidateResolver.resolve(model, headers, tenantId);
        if (group.isPresent()) {
            return group.get();
        }

        // 2. Semantic routing for blank-model requests
        if (semanticGroupRouter != null && (model == null || model.isBlank())) {
            Optional<SemanticGroupRouter.SemanticMatch> semanticMatch =
                    semanticGroupRouter.resolveGroup(request.messages());
            if (semanticMatch.isPresent()) {
                return candidateResolver.resolve(semanticMatch.get().groupName())
                        .orElseGet(() -> concreteRoute(model, pipeline));
            }
        }

        // 3. Concrete model — snapshot-routed: Gate-1 resolution guaranteed a registry record.
        return concreteRoute(model, pipeline);
    }

    /**
     * Turns a concrete model into a candidate set — THE one (hardened) path: the pinned snapshot
     * NAMES the model's provider (the {@code priority} head), then every other provider joins the
     * availability tail with its configured fallback model (e.g. Ollama can't serve a
     * {@code claude-*} model → {@code llama3.2}); the E(r) filter keeps only in-contract hops and
     * the filter chain + per-candidate fallback in {@link #completeViaGroup} do the rest.
     *
     * <p>The legacy no-pipeline branch (provider-by-prefix {@code selectPrimary} + the
     * {@code supports()} substitution that silently swapped any unrecognized id for the
     * provider's fallback model) is REMOVED: production always routes through Gate-1 resolution,
     * which pins {@code pipeline} and guarantees the model's registry record in the SAME
     * snapshot. Reaching here without either is a broken caller contract, and it fails loudly —
     * never a silent wrong-provider substitution.
     */
    private ResolvedGroup concreteRoute(String requestedModel, PipelineContext pipeline) {
        if (pipeline == null || pipeline.snapshot() == null) {
            throw new IllegalStateException("concreteRoute('" + requestedModel + "') reached without "
                    + "a pipeline context — every concrete-model request must pass Gate-1 resolution "
                    + "(the legacy no-pipeline path was removed)");
        }
        dev.pointsman.gateway.registry.RegistrySnapshot snapshot = pipeline.snapshot();
        dev.pointsman.gateway.registry.RegistrySnapshot.ModelEntry entry =
                snapshot.models().get(requestedModel);
        if (entry == null) {
            // Impossible by construction (the route key is outcome-derived from THIS snapshot);
            // if it ever fires, resolution and routing disagreed — an invariant breach, not a 404.
            throw new IllegalStateException("concreteRoute('" + requestedModel + "') has no registry "
                    + "record in the pinned snapshot (version " + snapshot.version() + ") — "
                    + "resolution/routing snapshot mismatch");
        }
        List<RouteCandidate> candidates = new ArrayList<>();
        candidates.add(RouteCandidate.of(entry.provider(), requestedModel));
        providers.stream()
                .filter(p -> !p.name().equals(entry.provider()))
                .forEach(p -> {
                    String fallback = snapshot.providerFallbacks().get(p.name());
                    if (fallback != null && !fallback.isBlank()) {
                        candidates.add(RouteCandidate.of(p.name(), fallback));
                    }
                });
        return new ResolvedGroup(requestedModel, candidates, PriorityStrategy.NAME, null, null, false, false, true);
    }

    /** Creates a copy of {@code req} with only the model field replaced. Delegates to the DTO's
     *  own copy (V-14): this twin rebuilt six fields by hand and dropped the tools and, since
     *  R5, every request control on the hop. */
    private static ChatCompletionRequest withModel(ChatCompletionRequest req, String model) {
        return req.withModel(model);
    }

    // ── Resilience4j wrappers ──────────────────────────────────────────────────

    /**
     * The breaker for a provider, with the retryable-only RECORDING rule on dynamic creation:
     * the yml instances (openai/anthropic/ollama) already exist with their customizers and are
     * returned as-is; a row-backed provider's breaker is created here on first traffic and
     * previously inherited configs.default WITHOUT the predicate - counting caller errors and
     * billing exhaustion toward opening (see BreakerRecordingConfig.retryableOnly).
     */
    private CircuitBreaker breakerFor(String providerName) {
        return ProviderBreakers.forProvider(cbRegistry, providerName);
    }

    /**
     * V52: ONE DISPATCH PER PHYSICAL SEND. The dispatch begins INSIDE the retry, so a retried send is its
     * own record (a timed-out first send used to vanish under the retry's single attempt id), and INSIDE the
     * breaker, so an open breaker refuses before anything is minted: a refusal is not a send.
     */
    private ChatCompletionResponse resilientComplete(LlmProvider provider, ChatCompletionRequest req,
                                                     PipelineContext pipeline, RouteCandidate candidate,
                                                     RoutingOutcome.Capture capture, int rung,
                                                     java.util.concurrent.atomic.AtomicReference<dev.pointsman.gateway.tenancy.ProviderDispatch> serving,
                                                     java.util.concurrent.atomic.AtomicReference<dev.pointsman.gateway.tenancy.ProviderDispatch.Outcome> lastFailedSend,
                                                     String refusedUnsent) {
        CircuitBreaker cb    = breakerFor(provider.name());
        Retry          retry = connectOnlyRetry(provider.name());
        java.util.concurrent.atomic.AtomicInteger tries = new java.util.concurrent.atomic.AtomicInteger();

        Supplier<ChatCompletionResponse> send = () -> {
            dev.pointsman.gateway.tenancy.ProviderDispatch dispatch =
                    beginDispatch(pipeline, candidate, capture, rung, tries.incrementAndGet(), false);
            // PF-AO-1: this try's accepted serving identities, from the PINNED snapshot (every retry and hop pins it)
            dev.pointsman.gateway.proxy.NativeUsageCapture.Expectation expectation = expectationFor(pipeline, candidate);
            try {
                if (refusedUnsent != null) {
                    // review 54 F3: a pool with no usable key - refused here, recorded NOT_SENT, never sent with a default
                    throw new dev.pointsman.gateway.exception.ProviderUnavailableException(provider.name(), candidate.model(),
                            new SingleAttemptDispatch.NotDispatchedException(refusedUnsent));
                }
                // Phase B: this try's own dispatch id rides the wire (beginDispatch just minted it on the capture).
                ChatCompletionResponse response =
                        dev.pointsman.gateway.proxy.DispatchHeader.withSync(wireDispatchId(capture),
                                () -> dev.pointsman.gateway.proxy.NativeUsageCapture.expecting(expectation,
                                        () -> boundComplete(provider, req, pipeline)));
                serving.set(dispatch);
                capture.servingIdentity(expectation);
                return response;
            } catch (RuntimeException | Error failure) {
                // An Error (a StackOverflowError deep in a client, say) is a terminal path too: without this the
                // dispatch stayed an intent until the next restart (review of e8a52182, the sync twin).
                lastFailedSend.set(settleFailedDispatch(dispatch, failure, candidate));
                throw failure;
            }
        };
        Supplier<ChatCompletionResponse> decorated =
                Retry.decorateSupplier(retry, CircuitBreaker.decorateSupplier(cb, send));
        return decorated.get();
    }
}
