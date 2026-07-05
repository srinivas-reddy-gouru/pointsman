package io.illg.gateway.routing;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import io.illg.gateway.api.dto.ChatChunk;
import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.registry.ModelRegistry;
import io.illg.gateway.exception.BudgetExceededException;
import io.illg.gateway.exception.ModelCapabilityException;
import io.illg.gateway.exception.RateLimitException;
import io.illg.gateway.observability.RequestCorrelationFilter;
import io.illg.gateway.routing.CandidateResolver.ResolvedGroup;
import io.illg.gateway.routing.strategy.PriorityStrategy;
import io.illg.gateway.routing.strategy.RouteCandidate;
import io.illg.gateway.routing.strategy.RoutingContext;
import io.illg.gateway.routing.strategy.RoutingDecision;
import io.illg.gateway.routing.strategy.RoutingStrategyRegistry;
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
 * <p>Delegates primary-provider selection entirely to {@link RouterStrategy}.
 * The current implementation is {@link StaticRulesRouter} (YAML regex rules).
 * Week 8 swaps in {@code AdaptiveRouter} (bandit-based) without changing this class.
 *
 * <h2>Fallback chain</h2>
 * <p>On provider failure the remaining providers are tried in registration order,
 * each with a substituted fallback model (configurable via {@code illg.providers.*}).
 * Non-retryable errors (context window exceeded, content policy, bad request) skip
 * the fallback chain — retrying with the same prompt at another provider would fail
 * for the same reason.
 *
 * <h2>Resilience4j</h2>
 * <p>Each provider call is wrapped with a per-provider {@link CircuitBreaker} and
 * {@link Retry}. Instance names match {@link LlmProvider#name()} (e.g. {@code "openai"}).
 * If no named instance exists in the registry the library falls back to defaults.
 */
@Service
public class ModelRouter {

    private static final Logger log = LoggerFactory.getLogger(ModelRouter.class);

    /** MDC key carrying the resolver's inferred provider family — a soft preference within a tier. */
    public static final String PREFERRED_PROVIDER = "illg-preferred-provider";

    /**
     * MDC key carrying the client's {@code X-Include-Reasoning: true} opt-in (the Portkey-style
     * strict-compliance escape hatch): providers with the {@code reasoningField} quirk pass
     * {@code reasoning_content} through to the client ONLY when this is set. Rides MDC like
     * {@link #PREFERRED_PROVIDER} — request-scoped, cleared by RequestCorrelationFilter, and
     * snapshot-propagated across the streaming pipeline (invariant #3).
     */
    public static final String INCLUDE_REASONING = "illg-include-reasoning";

    private final List<LlmProvider>       providers;
    private final RouterStrategy          routerStrategy;
    private final CircuitBreakerRegistry  cbRegistry;
    private final RetryRegistry           retryRegistry;
    private final ModelRegistry           modelRegistry;
    private final ModelAliasResolver      aliasResolver;
    private final CandidateResolver       candidateResolver;
    private final RoutingStrategyRegistry strategyRegistry;
    private final DeploymentRegistry      deploymentRegistry;
    private final RouteFilterChain        filterChain;
    private final ProviderHealthRegistry  healthRegistry;
    private final CooldownCache           cooldownCache;
    private final SemanticGroupRouter     semanticGroupRouter;   // null when no groups have descriptions
    /** R2 propensity log (nullable in unit fixtures): non-bandit decisions log here; the bandit
     *  logs its own (it alone holds the exact posterior snapshot it sampled from). */
    private final DecisionLogger decisionLogger;
    /** R5 bandit-as-advisor (nullable in unit fixtures): posterior-derived weights for flagged
     *  weighted-random groups, fail-static to the operator's weights. */
    private final io.illg.gateway.routing.bandit.LearnedWeightsAdvisor learnedWeightsAdvisor;

    /** Row-backed providers (registry Phase 2); optional so the ctor (and its many tests) is untouched. */
    private volatile DynamicProviderSource dynamicProviders;

    /** The route-span seam (setter-injected like the dynamic source, so unit fixtures stay untouched;
     *  the default no-ops exactly like tracing-off production). */
    private volatile io.illg.gateway.observability.GatewayTracing tracing =
            io.illg.gateway.observability.GatewayTracing.disabled();

    public ModelRouter(List<LlmProvider> providers,
                       RouterStrategy routerStrategy,
                       CircuitBreakerRegistry cbRegistry,
                       RetryRegistry retryRegistry,
                       ModelRegistry modelRegistry,
                       ModelAliasResolver aliasResolver,
                       CandidateResolver candidateResolver,
                       RoutingStrategyRegistry strategyRegistry,
                       DeploymentRegistry deploymentRegistry,
                       RouteFilterChain filterChain,
                       ProviderHealthRegistry healthRegistry,
                       CooldownCache cooldownCache,
                       SemanticGroupRouter semanticGroupRouter,
                       DecisionLogger decisionLogger,
                       // Bandit-gated bean (illg.bandit.enabled) — @Nullable so bandit-off
                       // contexts wire the router with the advisor simply absent (fail-static).
                       @org.springframework.lang.Nullable
                       io.illg.gateway.routing.bandit.LearnedWeightsAdvisor learnedWeightsAdvisor) {
        this.providers           = providers;
        this.routerStrategy      = routerStrategy;
        this.cbRegistry          = cbRegistry;
        this.retryRegistry       = retryRegistry;
        this.modelRegistry        = modelRegistry;
        this.aliasResolver       = aliasResolver;
        this.candidateResolver   = candidateResolver;
        this.strategyRegistry    = strategyRegistry;
        this.deploymentRegistry  = deploymentRegistry;
        this.filterChain         = filterChain;
        this.healthRegistry      = healthRegistry;
        this.cooldownCache       = cooldownCache;
        this.semanticGroupRouter = semanticGroupRouter;
        this.decisionLogger = decisionLogger;
        this.learnedWeightsAdvisor = learnedWeightsAdvisor;
        log.info("ModelRouter initialised with providers: {} | legacy strategy: {} | strategy ladder: {}",
                providers.stream().map(LlmProvider::name).toList(),
                routerStrategy.getClass().getSimpleName(),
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
        return routeAcrossTiers(request, requestHeaders,
                group -> completeViaGroup(request, group, outcome, pipeline), pipeline);
    }

    /** Overload for callers that don't have headers (e.g. tests, internal use). */
    public ChatCompletionResponse complete(ChatCompletionRequest request) {
        return complete(request, Map.of());
    }

    /**
     * Runs the routing executor over the entry group, moving to another tier when a group has no
     * <em>available</em> candidate — by <b>direction of failure</b>:
     * <ul>
     *   <li><b>capability gap</b> ({@link ModelCapabilityException}) → escalate up to a more-capable tier.</li>
     *   <li><b>over budget</b> ({@link BudgetExceededException}) → downgrade to a cheaper tier.</li>
     * </ul>
     */
    private <T> T routeAcrossTiers(ChatCompletionRequest request, Map<String, String> headers,
                                    Function<ResolvedGroup, T> executor) {
        return routeAcrossTiers(request, headers, executor, null);
    }

    private <T> T routeAcrossTiers(ChatCompletionRequest request, Map<String, String> headers,
                                    Function<ResolvedGroup, T> executor, PipelineContext pipeline) {
        ResolvedGroup group = resolveRoute(request.model(), headers, request, pipeline);
        Set<String> visited = new HashSet<>();
        RuntimeException unavailable = null;
        while (group != null && visited.add(group.name())) {
            try {
                return executor.apply(group);
            } catch (ModelCapabilityException e) {
                unavailable = e;
                ResolvedGroup up = candidateResolver.escalationTarget(group.name()).orElse(null);
                if (up != null) {
                    log.info("[tier '{}'] no capable candidate → escalate up to '{}'", group.name(), up.name());
                }
                group = up;
            } catch (BudgetExceededException e) {
                // Dormant in v0.1: its thrower (BudgetFilter / per-model budgets) was removed at the
                // legacy cutover; the downgrade seam stays for the v0.2 rebuild (see docs/ROADMAP.md).
                unavailable = e;
                ResolvedGroup down = nextTier(group);
                if (down != null) {
                    log.info("[tier '{}'] all over budget → downgrade to '{}'", group.name(), group.downgradeTo());
                }
                group = down;
            }
        }
        throw unavailable != null ? unavailable
                : new RuntimeException("No routing candidates available for '" + request.model() + "'");
    }

    /** The next cheaper tier to try, resolved from {@code downgrade-to}, or {@code null} if there is none. */
    private ResolvedGroup nextTier(ResolvedGroup group) {
        String to = group.downgradeTo();
        return (to == null || to.isBlank()) ? null : candidateResolver.resolve(to).orElse(null);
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
        return routeAcrossTiers(request, requestHeaders,
                group -> streamViaGroup(request, group, outcome, pipeline), pipeline);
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
    private ChatCompletionResponse completeViaGroup(ChatCompletionRequest request, ResolvedGroup group,
                                                    RoutingOutcome.Capture outcome, PipelineContext pipeline) {
        Routed routed = route(request, group, outcome, pipeline);
        List<RouteCandidate> candidates = routed.candidates();
        RoutingDecision decision = routed.decision();
        RoutingOutcome decided = routed.decided();
        log.info("[group '{}'] strategy={} chose {} (decisionId={})",
                request.model(), decision.strategy(), decision.candidate().id(), decision.decisionId());

        List<RouteCandidate> chain = chainFrom(candidates, decision.candidate());
        Exception lastException = null;
        for (RouteCandidate candidate : chain) {
            LlmProvider provider = providerByName(candidate.providerName());
            if (provider == null) {
                log.warn("[group] candidate {} references unknown provider '{}' — skipping",
                        candidate.id(), candidate.providerName());
                continue;
            }
            ChatCompletionRequest effective = withModel(request, candidate.model());
            // Feed the deployment registry that least-busy / latency strategies read: hold an in-flight
            // slot for the call and record its duration. The registry records latency on success only.
            deploymentRegistry.started(candidate.id());
            long startNanos = System.nanoTime();
            boolean success = false;
            try {
                gateTwo(candidate, pipeline);   // inv. 8: assert immediately pre-dispatch
                ChatCompletionResponse response = resilientComplete(provider, effective);
                success = true;
                // Feed ProviderHealthRegistry so RateLimitAwareStrategy / isAvailable() stay current.
                if (response.usage() != null) {
                    healthRegistry.recordOutbound(candidate.providerName(),
                            response.usage().promptTokens(), response.usage().completionTokens());
                }
                // Reward-attribution invariant: the reward must land on the arm that ACTUALLY
                // served. If the chain advanced past the sampler's choice, re-record the outcome
                // with the serving arm (same decisionId/key — it is still this request's decision).
                if (!candidate.id().equals(decided.armId())) {
                    outcome.record(decided.withArm(candidate.id()));
                }
                return response;
            } catch (io.illg.gateway.exception.GatewayException ge) {
                log.warn("[group] candidate {} failed [{}]: {}",
                        candidate.id(), ge.getClass().getSimpleName(), ge.getMessage());
                lastException = ge;
                if (ge instanceof RateLimitException) {
                    // Immediately pause this provider so the next request from any instance
                    // doesn't hammer it again during the rate-limit window.
                    cooldownCache.cooldown(candidate.providerName());
                }
                if (!ge.isRetryable()) {
                    break;   // same prompt would fail at every candidate for the same reason
                }
            } catch (Exception ex) {
                log.warn("[group] candidate {} failed: {}", candidate.id(), ex.getMessage());
                lastException = ex;
            } finally {
                deploymentRegistry.finished(candidate.id(), millisSince(startNanos), success);
            }
        }
        if (lastException instanceof io.illg.gateway.exception.GatewayException ge) {
            // Preserve the typed contract: the client gets the last candidate's real status/type/code
            // (429 rate_limit_error, 502 provider_auth_misconfigured, ...) instead of everything
            // flattening into the generic 502 wrapper below.
            throw ge;
        }
        throw new RuntimeException("All routing candidates exhausted. Last error: "
                + (lastException != null ? lastException.getMessage() : "unknown"), lastException);
    }

    /** Streaming group route: pick one candidate via the strategy and stream from it (no mid-stream fallback). */
    private Flux<ChatChunk> streamViaGroup(ChatCompletionRequest request, ResolvedGroup group,
                                           RoutingOutcome.Capture outcome, PipelineContext pipeline) {
        RoutingDecision decision = route(request, group, outcome, pipeline).decision();
        RouteCandidate candidate = decision.candidate();
        LlmProvider provider = providerByName(candidate.providerName());
        if (provider == null) {
            return Flux.error(new RuntimeException(
                    "Group candidate " + candidate.id() + " references unknown provider '"
                            + candidate.providerName() + "'"));
        }
        try {
            gateTwo(candidate, pipeline);   // inv. 8 — strictly pre-call: streams have no post-call recovery
        } catch (io.illg.gateway.exception.GateTwoBreachException breach) {
            return Flux.error(breach);
        }
        log.debug("[group '{}'] stream via {} (decisionId={})",
                request.model(), candidate.id(), decision.decisionId());
        CircuitBreaker cb = cbRegistry.circuitBreaker(provider.name());
        // Track the registry over the stream's lifecycle: take an in-flight slot on subscribe and
        // release it on any terminal signal, recording latency only when the stream completed cleanly.
        // Lazily (doOnSubscribe) so a Flux that's never subscribed never leaks an in-flight slot.
        AtomicLong startNanos = new AtomicLong();
        return provider.stream(withModel(request, candidate.model()))
                .transform(CircuitBreakerOperator.of(cb))
                .doOnSubscribe(s -> {
                    deploymentRegistry.started(candidate.id());
                    startNanos.set(System.nanoTime());
                })
                .doFinally(signal -> deploymentRegistry.finished(
                        candidate.id(), millisSince(startNanos.get()), signal == SignalType.ON_COMPLETE));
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
    private Routed route(ChatCompletionRequest request, ResolvedGroup group,
                         RoutingOutcome.Capture outcome, PipelineContext pipeline) {
        return tracing.in("route", span -> {
            List<RouteCandidate> filtered =
                    filterChain.apply(group.candidates(), new RouteContext(request, request.model(), pipeline));
            // Intent fidelity (inv. 10): a Target outcome fixes the MODEL — the strategy (bandit
            // included) SELECTS only among that model's deployments; model-level freedom exists
            // only for RouteSet outcomes. The FAILURE chain below keeps the full E(r)-filtered
            // set: post-failure cross-model advance is the sanctioned fallback ladder (existing
            // behavior, kept within the contract by the E(r) filter; its governance is S9) —
            // never the strategy's own choice. Narrowing yields nothing (target's deployments all
            // health-filtered away) → the full set stands (pre-S9 availability semantics).
            List<RouteCandidate> selectable = filtered;
            if (pipeline != null
                    && pipeline.outcome() instanceof ResolutionOutcome.Target(String modelId, var r, var d)) {
                List<RouteCandidate> ofTarget = filtered.stream()
                        .filter(c -> modelId.equals(c.model()))
                        .toList();
                if (!ofTarget.isEmpty()) {
                    selectable = ofTarget;
                }
            }
            Advised advised = advise(group, request, selectable);
            List<RouteCandidate> candidates = advised.candidates();
            RoutingDecision decision = withAdvisedProvenance(
                    decide(request, group, candidates), advised);
            RoutingOutcome decided = RoutingOutcome.from(decision, System.currentTimeMillis(),
                    candidates.stream().map(RouteCandidate::id).toList());
            outcome.record(decided);
            logDecision(decision, candidates);
            io.illg.gateway.observability.GatewayTracing.tag(span, "illg.strategy", decision.strategy());
            io.illg.gateway.observability.GatewayTracing.tag(span, "illg.arm", decision.candidate().id());
            io.illg.gateway.observability.GatewayTracing.tag(span, "illg.decision_id", decision.decisionId());
            io.illg.gateway.observability.GatewayTracing.tag(span, "illg.provenance", decided.provenance());
            io.illg.gateway.observability.GatewayTracing.tag(span, "illg.candidates",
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
                || !io.illg.gateway.routing.strategy.WeightedRandomStrategy.NAME.equals(group.strategyName())) {
            return new Advised(candidates, null);
        }
        String samplingKey = currentTenant() + ":"
                + io.illg.gateway.routing.bandit.TaskTypeClassifier.classify(request.messages());
        return learnedWeightsAdvisor.learnedCandidates(samplingKey, candidates)
                .map(learned -> new Advised(learned, "learned_weights"))
                .orElseGet(() -> new Advised(candidates, "static_weights"));
    }

    private static RoutingDecision withAdvisedProvenance(RoutingDecision decision, Advised advised) {
        if (advised.provenance() == null) {
            return decision;
        }
        return new RoutingDecision(decision.candidate(), decision.decisionId(),
                decision.strategy(), decision.samplingKey(), advised.provenance());
    }

    /** R2: log non-bandit decisions (the bandit logs its own, with its exact posterior snapshot). */
    private void logDecision(RoutingDecision decision, List<RouteCandidate> candidates) {
        if (decisionLogger != null
                && !io.illg.gateway.routing.bandit.BanditStrategy.NAME.equals(decision.strategy())
                && !io.illg.gateway.routing.bandit.LinTSStrategy.NAME.equals(decision.strategy())) {
            decisionLogger.logStatic(decision, candidates);   // learning strategies log their own
        }
    }

    /** Elapsed wall-clock milliseconds since a {@code System.nanoTime()} mark. */
    private static long millisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    /** The chosen candidate first, then the remaining candidates in their configured order. */
    private static List<RouteCandidate> chainFrom(List<RouteCandidate> candidates, RouteCandidate chosen) {
        List<RouteCandidate> chain = new ArrayList<>();
        chain.add(chosen);
        candidates.stream().filter(c -> !c.id().equals(chosen.id())).forEach(chain::add);
        return chain;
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

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setGatewayTracing(io.illg.gateway.observability.GatewayTracing tracing) {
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
            throw new io.illg.gateway.exception.GateTwoBreachException(candidate.id(), violation);
        }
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
    private RoutingDecision decide(ChatCompletionRequest request, ResolvedGroup group, List<RouteCandidate> candidates) {
        String preferred = MDC.get(PREFERRED_PROVIDER);
        if (preferred != null && !preferred.isBlank()) {
            RouteCandidate match = candidates.stream()
                    .filter(c -> preferred.equals(c.providerName()))
                    .findFirst().orElse(null);
            if (match != null) {
                return RoutingDecision.of(match, "family-preference");
            }
        }
        return strategyRegistry.get(group.strategyName())
                .select(RoutingContext.of(request.model(), currentTenant(), request.messages()), candidates);
    }

    // ── Provider selection ─────────────────────────────────────────────────────

    /**
     * Asks {@link RouterStrategy} for the provider name, then looks up the matching
     * {@link LlmProvider} bean. Falls back to the first registered provider if the
     * strategy returns a name that has no matching bean (configuration mismatch).
     */
    LlmProvider selectPrimary(String model) {
        String providerName = routerStrategy.selectProvider(model);
        LlmProvider resolved = providerByName(providerName);   // code beans first, then provider ROWS
        if (resolved != null) {
            return resolved;
        }
        log.warn("RouterStrategy selected provider='{}' for model='{}' but no bean or provider row "
                + "found; defaulting to '{}'", providerName, model, providers.getFirst().name());
        return providers.getFirst();
    }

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

        // 3. Concrete model — snapshot-first when the pipeline resolved it (Gate 1 guaranteed a
        //    registry record), provider-by-rules otherwise (legacy callers).
        return concreteRoute(model, pipeline);
    }

    /**
     * Turns a concrete model into a candidate set: the natural provider serving the requested model
     * first (the {@code priority} head), then every other provider with its configured fallback model
     * (e.g. Ollama can't serve a {@code claude-*} model → {@code llama3.2}). This replaces the old
     * legacy fallback chain — the filter chain and per-candidate fallback in {@link #completeViaGroup}
     * now do the work, so concrete-model requests get the constraint/budget/health filters too.
     */
    private ResolvedGroup concreteRoute(String requestedModel, PipelineContext pipeline) {
        // Pipeline path (Spine ①): the model came out of Gate-1 resolution, so the pinned snapshot
        // NAMES its provider — route there, never through the code adapters' hardcoded prefix
        // supports() lists (which silently substituted the provider's fallback model for any id
        // outside gpt-*/claude-*/llama*, found when fixture models routed to gpt-4o-mini). The
        // availability tail keeps the other providers' snapshot fallback models; the E(r) filter
        // keeps only in-contract hops.
        if (pipeline != null) {
            io.illg.gateway.registry.RegistrySnapshot snapshot = pipeline.snapshot();
            io.illg.gateway.registry.RegistrySnapshot.ModelEntry entry =
                    snapshot.models().get(requestedModel);
            if (entry != null) {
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
                return new ResolvedGroup(requestedModel, candidates, PriorityStrategy.NAME, null, null);
            }
        }
        // Legacy path (no pipeline): provider-by-rules + supports()-based substitution, unchanged.
        String model = aliasResolver.resolve(requestedModel);
        LlmProvider primary = selectPrimary(model);
        List<RouteCandidate> candidates = new ArrayList<>();
        candidates.add(RouteCandidate.of(primary.name(), substitutedModel(primary, model)));
        providers.stream()
                .filter(p -> !p.name().equals(primary.name()))
                .forEach(p -> candidates.add(RouteCandidate.of(p.name(), substitutedModel(p, model))));
        return new ResolvedGroup(model, candidates, PriorityStrategy.NAME, null, null);
    }

    /** The model to send to {@code provider}: the requested model if it serves it, else its fallback model. */
    private String substitutedModel(LlmProvider provider, String model) {
        return provider.supports(model) ? model : getFallbackModelForProvider(provider.name());
    }

    /** The configured fallback model for the given provider name; used by {@link #concreteRoute}. */
    private String getFallbackModelForProvider(String providerName) {
        return switch (providerName) {
            case "anthropic" -> modelRegistry.snapshot().providerFallbacks().get("anthropic");
            case "ollama"    -> modelRegistry.snapshot().providerFallbacks().get("ollama");
            default          -> modelRegistry.snapshot().providerFallbacks().get("openai");
        };
    }

    /** Creates a copy of {@code req} with only the model field replaced. */
    private static ChatCompletionRequest withModel(ChatCompletionRequest req, String model) {
        return new ChatCompletionRequest(
                model, req.messages(), req.maxTokens(), req.temperature(), req.stream());
    }

    // ── Resilience4j wrappers ──────────────────────────────────────────────────

    private ChatCompletionResponse resilientComplete(LlmProvider provider,
                                                     ChatCompletionRequest req) {
        CircuitBreaker cb    = cbRegistry.circuitBreaker(provider.name());
        Retry          retry = retryRegistry.retry(provider.name());

        Supplier<ChatCompletionResponse> decorated =
                Retry.decorateSupplier(retry,
                        CircuitBreaker.decorateSupplier(cb,
                                () -> provider.complete(req)));
        return decorated.get();
    }
}
