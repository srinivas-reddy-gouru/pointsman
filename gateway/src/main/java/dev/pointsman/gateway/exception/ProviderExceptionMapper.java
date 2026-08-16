package dev.pointsman.gateway.exception;

import dev.pointsman.gateway.exception.strategy.GenericExceptionStrategy;
import dev.pointsman.gateway.exception.strategy.ProviderExceptionStrategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Registry that routes raw provider exceptions to the correct
 * {@link ProviderExceptionStrategy} and returns a typed {@link GatewayException}.
 *
 * <h2>Design: Open/Closed Principle</h2>
 * <p>This class contains <em>zero mapping logic</em>. All logic lives in
 * per-provider strategy classes. To support a new provider:
 * <ol>
 *   <li>Create a class that extends
 *       {@link dev.pointsman.gateway.exception.strategy.AbstractProviderExceptionStrategy}.</li>
 *   <li>Annotate it with {@code @Component}.</li>
 *   <li>Implement {@code supports()} to return {@code true} for the new provider name.</li>
 *   <li>Override {@code mapProviderSpecific()} if the provider has a unique error format.</li>
 * </ol>
 * No changes to this class, the abstract base, or any existing strategy are required.
 *
 * <h2>Strategy selection</h2>
 * <p>Spring injects all {@link ProviderExceptionStrategy} beans as an ordered list.
 * The first strategy whose {@code supports(provider)} returns {@code true} is used.
 * If none match, the {@link GenericExceptionStrategy} (not a Spring bean) handles it.
 *
 * <h2>Registered strategies (auto-discovered at startup)</h2>
 * <ul>
 *   <li>{@link dev.pointsman.gateway.exception.strategy.OpenAiExceptionStrategy} — {@code "openai"}</li>
 *   <li>{@link dev.pointsman.gateway.exception.strategy.AnthropicExceptionStrategy} — {@code "anthropic"}</li>
 *   <li>{@link dev.pointsman.gateway.exception.strategy.OllamaExceptionStrategy} — {@code "ollama"}</li>
 *   <li>{@link GenericExceptionStrategy} — any unrecognised provider (fallback, not a Spring bean)</li>
 * </ul>
 */
@Component
public class ProviderExceptionMapper {

    private static final Logger log = LoggerFactory.getLogger(ProviderExceptionMapper.class);

    /** Registered provider-specific strategies, injected by Spring in registration order. */
    private final List<ProviderExceptionStrategy> strategies;

    /** Last-resort fallback for providers with no registered strategy. */
    private static final ProviderExceptionStrategy GENERIC_FALLBACK = new GenericExceptionStrategy();

    public ProviderExceptionMapper(List<ProviderExceptionStrategy> strategies) {
        this.strategies = strategies;
        log.info("ProviderExceptionMapper registered {} strategies: {}",
                strategies.size(),
                strategies.stream().map(s -> s.getClass().getSimpleName()).toList());
    }

    /**
     * Map a raw exception from a provider into a typed {@link GatewayException}.
     *
     * <p>Delegates entirely to the strategy selected for {@code provider}.
     * Never returns {@code null}; never lets the raw exception propagate unwrapped.
     *
     * @param provider provider name: {@code "openai"}, {@code "anthropic"}, {@code "ollama"}, …
     * @param model    model ID at the time of failure
     * @param raw      the raw exception from Spring AI or the HTTP client
     * @return a typed {@link GatewayException}
     */
    public GatewayException map(String provider, String model, Throwable raw) {
        ProviderExceptionStrategy strategy = strategies.stream()
                .filter(s -> s.supports(provider))
                .findFirst()
                .orElse(GENERIC_FALLBACK);

        log.debug("provider={} using strategy={}", provider, strategy.getClass().getSimpleName());
        return strategy.map(provider, model, raw);
    }
}
