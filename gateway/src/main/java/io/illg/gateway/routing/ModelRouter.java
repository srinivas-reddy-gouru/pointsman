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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.List;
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

    private final List<LlmProvider>      providers;
    private final RouterStrategy         routerStrategy;
    private final CircuitBreakerRegistry cbRegistry;
    private final RetryRegistry          retryRegistry;
    private final ProviderProperties     props;

    public ModelRouter(List<LlmProvider> providers,
                       RouterStrategy routerStrategy,
                       CircuitBreakerRegistry cbRegistry,
                       RetryRegistry retryRegistry,
                       ProviderProperties props) {
        this.providers      = providers;
        this.routerStrategy = routerStrategy;
        this.cbRegistry     = cbRegistry;
        this.retryRegistry  = retryRegistry;
        this.props          = props;
        log.info("ModelRouter initialised with providers: {} | strategy: {}",
                providers.stream().map(LlmProvider::name).toList(),
                routerStrategy.getClass().getSimpleName());
    }

    // ── Public API ─────────────────────────────────────────────────────────────

    /**
     * Non-streaming: try the primary provider, then each fallback in order.
     *
     * <p>Non-retryable {@link io.illg.gateway.exception.GatewayException}s
     * (context-window exceeded, content-policy violation, bad request) short-circuit
     * the fallback chain immediately — the same prompt would fail at every provider.
     */
    public ChatCompletionResponse complete(ChatCompletionRequest request) {
        LlmProvider primary = selectPrimary(request.model());
        List<LlmProvider> chain = buildFallbackChain(primary);

        Exception lastException = null;
        for (LlmProvider provider : chain) {
            ChatCompletionRequest effectiveReq = substituteModel(request, provider);
            try {
                return resilientComplete(provider, effectiveReq);
            } catch (io.illg.gateway.exception.GatewayException ge) {
                log.warn("Provider {} failed for model={} [{}]: {}",
                        provider.name(), effectiveReq.model(),
                        ge.getClass().getSimpleName(), ge.getMessage());
                lastException = ge;
                if (!ge.isRetryable()) {
                    log.debug("Error is non-retryable — skipping remaining fallback providers");
                    break;
                }
            } catch (Exception ex) {
                log.warn("Provider {} failed for model={}: {}",
                        provider.name(), effectiveReq.model(), ex.getMessage());
                lastException = ex;
            }
        }
        throw new RuntimeException("All providers exhausted. Last error: "
                + (lastException != null ? lastException.getMessage() : "unknown"), lastException);
    }

    /**
     * Streaming: try the primary provider only.
     * (Fallback mid-stream is not possible — the HTTP response has already started.)
     * If the primary circuit is open the Flux errors immediately so the controller
     * can return a non-streaming fallback or an error SSE event.
     */
    public Flux<ChatChunk> stream(ChatCompletionRequest request) {
        LlmProvider primary = selectPrimary(request.model());
        log.debug("stream via provider={} model={}", primary.name(), request.model());
        CircuitBreaker cb = cbRegistry.circuitBreaker(primary.name());
        // resilience4j-reactor uses the Flux.transform operator pattern
        return primary.stream(request)
                .transform(CircuitBreakerOperator.of(cb));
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

    /** Returns [primary, ...remaining providers in registration order]. */
    private List<LlmProvider> buildFallbackChain(LlmProvider primary) {
        List<LlmProvider> chain = new java.util.ArrayList<>();
        chain.add(primary);
        providers.stream()
                .filter(p -> !p.name().equals(primary.name()))
                .forEach(chain::add);
        return chain;
    }

    /**
     * If this provider is NOT the natural home for the requested model,
     * substitute the provider's configured fallback model.
     */
    private ChatCompletionRequest substituteModel(ChatCompletionRequest req, LlmProvider provider) {
        if (provider.supports(req.model())) {
            return req;
        }
        String fallbackModel = switch (provider.name()) {
            case "anthropic" -> props.anthropicFallbackModel();
            case "ollama"    -> props.ollamaFallbackModel();
            default          -> props.openaiFallbackModel();
        };
        log.debug("Substituting model '{}' with '{}' for provider {}",
                req.model(), fallbackModel, provider.name());
        return new ChatCompletionRequest(
                fallbackModel,
                req.messages(),
                req.maxTokens(),
                req.temperature(),
                req.stream());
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
