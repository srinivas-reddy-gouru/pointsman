package dev.pointsman.gateway.exception.strategy;

import dev.pointsman.gateway.exception.GatewayException;
import org.springframework.stereotype.Component;

/**
 * Exception mapping strategy for the Ollama provider.
 *
 * <p>Ollama is a local server — the most common failure is a connection refused error
 * (Ollama is not running). This is handled by the generic connection-detection step in
 * {@link AbstractProviderExceptionStrategy}, so this strategy has no provider-specific
 * overrides at this time.
 *
 * <p>As Ollama evolves and introduces structured error responses, add body-pattern
 * handling here by overriding {@link #mapProviderSpecific} — without touching any
 * other class.
 */
@Component
public class OllamaExceptionStrategy extends AbstractProviderExceptionStrategy {

    @Override
    public boolean supports(String provider) {
        return "ollama".equals(provider);
    }

    // No provider-specific overrides needed yet — generic pipeline handles all Ollama errors.
    // Add overrides here as Ollama's error format evolves.
}
