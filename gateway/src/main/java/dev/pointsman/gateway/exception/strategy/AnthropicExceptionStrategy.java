package dev.pointsman.gateway.exception.strategy;

import dev.pointsman.gateway.exception.*;
import org.springframework.stereotype.Component;

/**
 * Exception mapping strategy for the Anthropic provider.
 *
 * <p>Handles Anthropic-specific error body patterns before the generic pipeline runs:
 * <ul>
 *   <li>{@code "overloaded_error"} (HTTP 529 or 503) → {@link ProviderUnavailableException}</li>
 *   <li>{@code "not_found_error"} (HTTP 404) → {@link ModelNotFoundException}
 *       — common cause: deprecated model ID (e.g. {@code claude-3-haiku-20240307})</li>
 *   <li>{@code "prompt is too long"} / {@code "too many tokens"} → {@link ContextWindowExceededException}</li>
 *   <li>{@code "content_policy_violation"} → {@link ContentPolicyException}</li>
 * </ul>
 *
 * <p>Note on HTTP 529: Anthropic occasionally uses a non-standard 529 status for
 * "overloaded". The generic pipeline maps 529 to {@link ProviderUnavailableException}
 * via the status switch, but the body check here fires first if the keyword is present.
 */
@Component
public class AnthropicExceptionStrategy extends AbstractProviderExceptionStrategy {

    @Override
    public boolean supports(String provider) {
        return "anthropic".equals(provider);
    }

    @Override
    protected GatewayException mapProviderSpecific(
            String provider, String model, Throwable raw, String responseBody) {
        if (responseBody == null) return null;
        String lower = responseBody.toLowerCase();

        // Anthropic-specific error type strings embedded in the JSON body
        if (lower.contains("overloaded_error")) {
            return new ProviderUnavailableException(provider, model, raw);
        }
        if (lower.contains("not_found_error")) {
            return new ModelNotFoundException(provider, model, raw);
        }
        if (lower.contains("prompt is too long") || lower.contains("too many tokens")) {
            return new ContextWindowExceededException(provider, model, raw);
        }
        if (lower.contains("content_policy_violation")) {
            return new ContentPolicyException(provider, model, raw);
        }

        return null;  // fall through to generic pipeline
    }
}
