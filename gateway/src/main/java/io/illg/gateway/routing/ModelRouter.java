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
 * Routes a {@link ChatCompletionRequest} to the correct upstream provider based on
 * model name prefix and executes a fallback chain when the primary provider fails.
 *
 * <h2>Routing rules</h2>
 * <table>
 *   <tr><th>Model prefix</th><th>Primary provider</th></tr>
 *   <tr><td>{@code gpt-*}, {@code o1-*}, {@code o3-*}</td><td>OpenAI</td></tr>
 *   <tr><td>{@code claude-*}</td><td>Anthropic</td></tr>
 *   <tr><td>{@code llama*}, {@code mistral*}, {@code phi*}, …</td><td>Ollama</td></tr>
 *   <tr><td>(unknown)</td><td>OpenAI (default)</td></tr>
 * </table>
 *
 * <h2>Fallback chain</h2>
 * OpenAI → Anthropic → Ollama.  On 4xx/5xx or timeout the next provider in the
 * chain is tried with a <em>default model</em> substituted for that provider
 * (configurable via {@code illg.providers.*}).
 *
 * <h2>Resilience4j</h2>
 * Each provider call is wrapped with a per-provider {@link CircuitBreaker} and
 * {@link Retry}. Instance names match {@link LlmProvider#name()} (e.g. "openai").
 * If no named instance exists in the registry the library falls back to defaults.
 */
@Service
public class ModelRouter {

    private static final Logger log = LoggerFactory.getLogger(ModelRouter.class);

    private final List<LlmProvider>      providers;
    private final CircuitBreakerRegistry cbRegistry;
    private final RetryRegistry          retryRegistry;
    private final ProviderProperties     props;

    public ModelRouter(List<LlmProvider> providers,
                       CircuitBreakerRegistry cbRegistry,
                       RetryRegistry retryRegistry,
                       ProviderProperties props) {
        this.providers    = providers;
        this.cbRegistry   = cbRegistry;
        this.retryRegistry = retryRegistry;
        this.props         = props;
        log.info("ModelRouter initialised with providers: {}",
                providers.stream().map(LlmProvider::name).toList());
    }

    // ── Public API ─────────────────────────────────────────────────────────────

    /** Non-streaming: try primary, then each fallback in order. */
    public ChatCompletionResponse complete(ChatCompletionRequest request) {
        LlmProvider primary = selectPrimary(request.model());
        List<LlmProvider> chain = buildFallbackChain(primary);

        Exception lastException = null;
        for (LlmProvider provider : chain) {
            ChatCompletionRequest effectiveReq = substituteModel(request, provider);
            try {
                return resilientComplete(provider, effectiveReq);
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

    LlmProvider selectPrimary(String model) {
        return providers.stream()
                .filter(p -> p.supports(model))
                .findFirst()
                .orElseGet(() -> {
                    // Unknown model → default to the first registered provider (OpenAI)
                    log.warn("No provider claims model='{}'; defaulting to {}", model,
                            providers.getFirst().name());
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
