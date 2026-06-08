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
import io.illg.gateway.exception.ModelNotFoundException;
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
    private final ModelAliasResolver     aliasResolver;

    public ModelRouter(List<LlmProvider> providers,
                       RouterStrategy routerStrategy,
                       CircuitBreakerRegistry cbRegistry,
                       RetryRegistry retryRegistry,
                       ProviderProperties props,
                       ModelAliasResolver aliasResolver) {
        this.providers      = providers;
        this.routerStrategy = routerStrategy;
        this.cbRegistry     = cbRegistry;
        this.retryRegistry  = retryRegistry;
        this.props          = props;
        this.aliasResolver  = aliasResolver;
        log.info("ModelRouter initialised with providers: {} | strategy: {}",
                providers.stream().map(LlmProvider::name).toList(),
                routerStrategy.getClass().getSimpleName());
    }

    // ── Public API ─────────────────────────────────────────────────────────────

    /**
     * Non-streaming: resolve alias → select primary provider → try each provider in
     * fallback order.
     *
     * <h2>Alias resolution</h2>
     * <p>Model names are first normalised via {@link ModelAliasResolver}: deprecated
     * IDs (e.g. {@code claude-3-haiku-20240307}) and common aliases (e.g.
     * {@code claude-haiku}) are mapped to their canonical equivalents before any
     * routing decision is made.
     *
     * <h2>Intra-provider fallback on 404</h2>
     * <p>When the <em>natural</em> provider for a model returns
     * {@link ModelNotFoundException} — e.g. Anthropic for a {@code claude-*} model
     * that turns out to be a typo ({@code claude-haiku-4-5-6}) — the router retries
     * once on the <em>same</em> provider with its configured fallback model
     * ({@code claude-haiku-4-5}) before cascading to an entirely different provider.
     * This avoids returning a GPT response when the caller clearly intended Claude.
     *
     * <h2>Non-retryable errors</h2>
     * <p>Context-window exceeded, content-policy, invalid request, and authentication
     * errors short-circuit the chain immediately — the same prompt would fail at every
     * provider for the same reason.
     */
    public ChatCompletionResponse complete(ChatCompletionRequest request) {
        // Step 1 — normalise the model name via the alias map
        ChatCompletionRequest resolvedRequest = resolveAlias(request);

        LlmProvider primary = selectPrimary(resolvedRequest.model());
        List<LlmProvider> chain = buildFallbackChain(primary);

        Exception lastException = null;
        for (LlmProvider provider : chain) {
            ChatCompletionRequest effectiveReq = substituteModel(resolvedRequest, provider);
            try {
                return resilientComplete(provider, effectiveReq);

            } catch (ModelNotFoundException mnfe) {
                // 404 on the natural provider for this model family → try same-provider fallback
                // before cross-provider cascade (handles typos like "claude-haiku-4-5-6")
                log.warn("[{}] model='{}' not found — attempting same-provider fallback",
                        provider.name(), effectiveReq.model());
                lastException = mnfe;

                if (provider.supports(effectiveReq.model())) {
                    String fallback = getFallbackModelForProvider(provider.name());
                    if (!fallback.equals(effectiveReq.model())) {
                        log.info("[{}] retrying with fallback model '{}' before cross-provider cascade",
                                provider.name(), fallback);
                        try {
                            return resilientComplete(provider, withModel(effectiveReq, fallback));
                        } catch (io.illg.gateway.exception.GatewayException retryGe) {
                            log.warn("[{}] same-provider retry failed [{}]: {}",
                                    provider.name(), retryGe.getClass().getSimpleName(), retryGe.getMessage());
                            lastException = retryGe;
                            if (!retryGe.isRetryable()) {
                                log.debug("Non-retryable error on same-provider retry — aborting chain");
                                break;
                            }
                        } catch (Exception retryEx) {
                            log.warn("[{}] same-provider retry threw unexpected exception: {}",
                                    provider.name(), retryEx.getMessage());
                            lastException = retryEx;
                        }
                    }
                }
                // Continue to next provider in the chain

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
     * Streaming: resolve alias → try the primary provider only.
     *
     * <p>Fallback mid-stream is not possible — the HTTP response has already started.
     * If the primary circuit is open the Flux errors immediately so the controller
     * can return a non-streaming fallback or an error SSE event.
     */
    public Flux<ChatChunk> stream(ChatCompletionRequest request) {
        ChatCompletionRequest resolvedRequest = resolveAlias(request);
        LlmProvider primary = selectPrimary(resolvedRequest.model());
        log.debug("stream via provider={} model={}", primary.name(), resolvedRequest.model());
        CircuitBreaker cb = cbRegistry.circuitBreaker(primary.name());
        // resilience4j-reactor uses the Flux.transform operator pattern
        return primary.stream(resolvedRequest)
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
     *
     * <p>Example: when Ollama receives a {@code claude-*} request as part of the
     * fallback chain, it cannot serve that model; substitute with {@code llama3.2}.
     */
    private ChatCompletionRequest substituteModel(ChatCompletionRequest req, LlmProvider provider) {
        if (provider.supports(req.model())) {
            return req;
        }
        String fallbackModel = getFallbackModelForProvider(provider.name());
        log.debug("Substituting model '{}' with '{}' for provider {}",
                req.model(), fallbackModel, provider.name());
        return withModel(req, fallbackModel);
    }

    /**
     * Returns the configured fallback model for the given provider name.
     * Used both by {@link #substituteModel} and by the intra-provider 404 retry.
     */
    private String getFallbackModelForProvider(String providerName) {
        return switch (providerName) {
            case "anthropic" -> props.anthropicFallbackModel();
            case "ollama"    -> props.ollamaFallbackModel();
            default          -> props.openaiFallbackModel();
        };
    }

    /**
     * Resolves the model alias (if any) before routing.
     * Returns the original request unchanged when no alias exists.
     */
    private ChatCompletionRequest resolveAlias(ChatCompletionRequest req) {
        String original  = req.model();
        String canonical = aliasResolver.resolve(original);
        if (canonical != null && !canonical.equals(original)) {
            log.info("Model alias resolved: '{}' → '{}'", original, canonical);
            return withModel(req, canonical);
        }
        return req;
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
