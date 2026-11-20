package dev.pointsman.gateway.exception.strategy;

import dev.pointsman.gateway.exception.GatewayException;

/**
 * Contract for per-provider exception mapping.
 *
 * <h2>Open/Closed design</h2>
 * <p>To add exception handling for a <em>new</em> provider, create a Spring
 * {@code @Component} that implements this interface — no existing code changes needed.
 * {@link dev.pointsman.gateway.exception.ProviderExceptionMapper} discovers all registered
 * implementations automatically via Spring's {@code List<ProviderExceptionStrategy>}
 * injection.
 *
 * <h2>Implementation guide</h2>
 * <p>Extend {@link AbstractProviderExceptionStrategy} instead of implementing this
 * interface directly. The abstract base runs the full generic pipeline
 * (connection error → timeout → provider-specific hook → HTTP status → keyword fallback)
 * so your strategy only needs to override
 * {@link AbstractProviderExceptionStrategy#mapProviderSpecific} for the parts that
 * differ from the generic behaviour.
 *
 * <pre>
 * {@code
 * @Component
 * public class GeminiExceptionStrategy extends AbstractProviderExceptionStrategy {
 *
 *     @Override
 *     public boolean supports(String provider) { return "gemini".equals(provider); }
 *
 *     @Override
 *     protected GatewayException mapProviderSpecific(
 *             String provider, String model, Throwable raw, String responseBody) {
 *         if (responseBody != null && responseBody.contains("RESOURCE_EXHAUSTED"))
 *             return new RateLimitException(provider, model, raw);
 *         return null;  // fall through to generic pipeline
 *     }
 * }
 * }
 * </pre>
 */
public interface ProviderExceptionStrategy {

    /**
     * Returns {@code true} if this strategy handles exceptions for the given provider name.
     *
     * <p>Provider names match the value returned by
     * {@link dev.pointsman.gateway.routing.LlmProvider#name()}: {@code "openai"},
     * {@code "anthropic"}, {@code "ollama"}, etc.
     *
     * <p>Only one strategy should return {@code true} per provider name.
     * If multiple match, the first one found wins (registration order via {@code @Order}).
     */
    boolean supports(String provider);

    /**
     * Map a raw exception from this provider into a typed {@link GatewayException}.
     *
     * <p>Implementations must never return {@code null} and must never let the
     * original exception propagate unwrapped — every raw throwable must become a
     * {@link GatewayException}.
     *
     * @param provider provider name (already verified by {@link #supports})
     * @param model    model ID at the time of failure (may be a substituted fallback model)
     * @param raw      the raw exception thrown by Spring AI or the HTTP client
     * @return a typed {@link GatewayException}; never {@code null}
     */
    GatewayException map(String provider, String model, Throwable raw);
}
