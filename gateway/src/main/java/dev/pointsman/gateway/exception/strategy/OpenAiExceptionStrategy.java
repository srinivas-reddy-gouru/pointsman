package dev.pointsman.gateway.exception.strategy;

import dev.pointsman.gateway.exception.*;
import org.springframework.stereotype.Component;

/**
 * Exception mapping strategy for the OpenAI provider.
 *
 * <p>Handles OpenAI-specific error body patterns that the generic HTTP-status
 * dispatch cannot distinguish on its own:
 * <ul>
 *   <li>{@code "context_length_exceeded"} → {@link ContextWindowExceededException}</li>
 *   <li>{@code "content_filter"} / {@code "content_policy_violation"} → {@link ContentPolicyException}</li>
 * </ul>
 * All other errors fall through to the generic pipeline in
 * {@link AbstractProviderExceptionStrategy}.
 */
@Component
public class OpenAiExceptionStrategy extends AbstractProviderExceptionStrategy {

    @Override
    public boolean supports(String provider) {
        return "openai".equals(provider);
    }

    @Override
    protected GatewayException mapProviderSpecific(
            String provider, String model, Throwable raw, String responseBody) {
        if (responseBody == null) return null;
        String lower = responseBody.toLowerCase();

        // OpenAI returns these inside a 400 body — catch them before generic 400 handling
        if (lower.contains("context_length_exceeded") || lower.contains("maximum context length")) {
            return new ContextWindowExceededException(provider, model, raw);
        }
        if (lower.contains("content_filter") || lower.contains("content_policy_violation")) {
            return new ContentPolicyException(provider, model, raw);
        }

        return null;  // fall through
    }
}
