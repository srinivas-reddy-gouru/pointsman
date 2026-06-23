package io.illg.gateway.routing;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryRegistry;
import io.illg.gateway.api.dto.ChatChunk;
import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.config.ProviderProperties;
import io.illg.gateway.exception.BudgetExceededException;
import io.illg.gateway.exception.ModelCapabilityException;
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

    private final List<LlmProvider>      providers;
    private final RouterStrategy         routerStrategy;
    private final CircuitBreakerRegistry cbRegistry;
    private final RetryRegistry          retryRegistry;
    private final ProviderProperties     props;
    private final ModelAliasResolver     aliasResolver;
    private final CandidateResolver      candidateResolver;
    private final RoutingStrategyRegistry strategyRegistry;
    private final DeploymentRegistry     deploymentRegistry;
    private final RouteFilterChain       filterChain;

    public ModelRouter(List<LlmProvider> providers,
                       RouterStrategy routerStrategy,
                       CircuitBreakerRegistry cbRegistry,
                       RetryRegistry retryRegistry,
                       ProviderProperties props,
                       ModelAliasResolver aliasResolver,
                       CandidateResolver candidateResolver,
                       RoutingStrategyRegistry strategyRegistry,
                       DeploymentRegistry deploymentRegistry,
                       RouteFilterChain filterChain) {
        this.providers         = providers;
        this.routerStrategy    = routerStrategy;
        this.cbRegistry        = cbRegistry;
        this.retryRegistry     = retryRegistry;
        this.props             = props;
        this.aliasResolver     = aliasResolver;
        this.candidateResolver = candidateResolver;
        this.strategyRegistry  = strategyRegistry;
        this.deploymentRegistry = deploymentRegistry;
        this.filterChain       = filterChain;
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
     * <p>A concrete model becomes a candidate set via {@link #concreteRoute}: the natural provider with
     * the requested model, then the other providers with their configured fallback models, chosen by the
     * {@code priority} strategy (so the requested model is tried first). Model-name normalisation
     * (deprecated / versioned / unknown ids) is handled upstream at the front door
     * ({@code ChatCompletionsController} → {@link ModelResolver}); this method assumes a resolved name.
     */
    public ChatCompletionResponse complete(ChatCompletionRequest request) {
        return routeAcrossTiers(request, group -> completeViaGroup(request, group));
    }

    /**
     * Runs the routing executor over the entry group, moving to another tier when a group has no
     * <em>available</em> candidate — by <b>direction of failure</b>:
     * <ul>
     *   <li><b>capability gap</b> ({@link ModelCapabilityException}, no model can do the request) →
     *       <b>escalate up</b> to a more-capable tier; the fix is a tier that <em>has</em> the
     *       capability, which is almost always higher, not cheaper.</li>
     *   <li><b>over budget</b> ({@link BudgetExceededException}, none affordable) → <b>downgrade down</b>
     *       to a cheaper tier.</li>
     * </ul>
     * Only when the whole reachable chain is exhausted does the last tier's reason (422 / 402) propagate.
     * A visited set guards against cycles and bounds the traversal (each tier is tried at most once).
     */
    private <T> T routeAcrossTiers(ChatCompletionRequest request, Function<ResolvedGroup, T> executor) {
        ResolvedGroup group = resolveRoute(request.model());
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
     * Streaming: resolve alias → try the primary provider only.
     *
     * <p>Fallback mid-stream is not possible — the HTTP response has already started.
     * If the primary circuit is open the Flux errors immediately so the controller
     * can return a non-streaming fallback or an error SSE event.
     */
    public Flux<ChatChunk> stream(ChatCompletionRequest request) {
        // The filter chain runs synchronously inside streamViaGroup (before the Flux is built), so an
        // unavailable tier throws here and re-tiers — no mid-stream change once bytes are flowing.
        return routeAcrossTiers(request, group -> streamViaGroup(request, group));
    }

    // ── Model-group routing (strategy ladder) ──────────────────────────────────

    /**
     * Routes via a configured model group: the group's strategy picks a primary candidate, then the
     * router executes it and falls back through the remaining candidates (in configured order) on a
     * retryable failure — the same error taxonomy as the legacy path ({@code isRetryable()}).
     */
    private ChatCompletionResponse completeViaGroup(ChatCompletionRequest request, ResolvedGroup group) {
        // The pluggable filter chain narrows the candidates (constraint → budget → health → …) before selection.
        List<RouteCandidate> candidates =
                filterChain.apply(group.candidates(), new RouteContext(request, request.model()));
        RoutingDecision decision = decide(request, group, candidates);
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
                ChatCompletionResponse response = resilientComplete(provider, effective);
                success = true;
                return response;
            } catch (io.illg.gateway.exception.GatewayException ge) {
                log.warn("[group] candidate {} failed [{}]: {}",
                        candidate.id(), ge.getClass().getSimpleName(), ge.getMessage());
                lastException = ge;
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
        throw new RuntimeException("All routing candidates exhausted. Last error: "
                + (lastException != null ? lastException.getMessage() : "unknown"), lastException);
    }

    /** Streaming group route: pick one candidate via the strategy and stream from it (no mid-stream fallback). */
    private Flux<ChatChunk> streamViaGroup(ChatCompletionRequest request, ResolvedGroup group) {
        List<RouteCandidate> candidates =
                filterChain.apply(group.candidates(), new RouteContext(request, request.model()));
        RoutingDecision decision = decide(request, group, candidates);
        RouteCandidate candidate = decision.candidate();
        LlmProvider provider = providerByName(candidate.providerName());
        if (provider == null) {
            return Flux.error(new RuntimeException(
                    "Group candidate " + candidate.id() + " references unknown provider '"
                            + candidate.providerName() + "'"));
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
        return providers.stream().filter(p -> p.name().equals(name)).findFirst().orElse(null);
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
                .select(RoutingContext.of(request.model(), currentTenant()), candidates);
    }

    // ── Provider selection ─────────────────────────────────────────────────────

    /**
     * Asks {@link RouterStrategy} for the provider name, then looks up the matching
     * {@link LlmProvider} bean. Falls back to the first registered provider if the
     * strategy returns a name that has no matching bean (configuration mismatch).
     */
    LlmProvider selectPrimary(String model) {
        String providerName = routerStrategy.selectProvider(model);
        return providers.stream()
                .filter(p -> p.name().equals(providerName))
                .findFirst()
                .orElseGet(() -> {
                    log.warn("RouterStrategy selected provider='{}' for model='{}' but no bean found; "
                            + "defaulting to '{}'", providerName, model, providers.getFirst().name());
                    return providers.getFirst();
                });
    }

    /**
     * Resolves any requested model to a routable candidate set: a configured group's candidates + its
     * strategy, or — for a concrete model — {@link #concreteRoute}. Every request runs the same pipeline
     * from here.
     */
    private ResolvedGroup resolveRoute(String model) {
        return candidateResolver.resolve(model).orElseGet(() -> concreteRoute(model));
    }

    /**
     * Turns a concrete model into a candidate set: the natural provider serving the requested model
     * first (the {@code priority} head), then every other provider with its configured fallback model
     * (e.g. Ollama can't serve a {@code claude-*} model → {@code llama3.2}). This replaces the old
     * legacy fallback chain — the filter chain and per-candidate fallback in {@link #completeViaGroup}
     * now do the work, so concrete-model requests get the constraint/budget/health filters too.
     */
    private ResolvedGroup concreteRoute(String requestedModel) {
        String model = aliasResolver.resolve(requestedModel);
        LlmProvider primary = selectPrimary(model);
        List<RouteCandidate> candidates = new ArrayList<>();
        candidates.add(RouteCandidate.of(primary.name(), substitutedModel(primary, model)));
        providers.stream()
                .filter(p -> !p.name().equals(primary.name()))
                .forEach(p -> candidates.add(RouteCandidate.of(p.name(), substitutedModel(p, model))));
        return new ResolvedGroup(model, candidates, PriorityStrategy.NAME, null);
    }

    /** The model to send to {@code provider}: the requested model if it serves it, else its fallback model. */
    private String substitutedModel(LlmProvider provider, String model) {
        return provider.supports(model) ? model : getFallbackModelForProvider(provider.name());
    }

    /** The configured fallback model for the given provider name; used by {@link #concreteRoute}. */
    private String getFallbackModelForProvider(String providerName) {
        return switch (providerName) {
            case "anthropic" -> props.anthropicFallbackModel();
            case "ollama"    -> props.ollamaFallbackModel();
            default          -> props.openaiFallbackModel();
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
