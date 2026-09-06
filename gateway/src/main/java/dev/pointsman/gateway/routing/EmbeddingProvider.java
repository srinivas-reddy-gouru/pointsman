package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.EmbeddingsRequest;
import dev.pointsman.gateway.api.dto.EmbeddingsResponse;

/**
 * The embeddings verb - a SEPARATE interface, deliberately never a method on {@link LlmProvider}.
 *
 * <p>Not every provider can embed, and the absence has to be a TYPE fact: a caller asks
 * {@code provider instanceof EmbeddingProvider} and gets a refusal it can name, rather than
 * calling a method every adapter was forced to declare and catching whatever the one that
 * cannot embed throws at runtime. The Anthropic adapter never implements this, and that is the
 * point of the shape. Among the vendors onboarded today only OpenAI has a public embeddings
 * API; the OpenAI-compatible adapter carries the verb for any row whose vendor serves it.
 *
 * <p>Nothing calls this yet: no controller, no router dispatch. The router dispatch and the
 * endpoint are later slices; this slice is the verb and the proof that an adapter can produce
 * vectors.
 */
public interface EmbeddingProvider {

    /**
     * Embed every text in {@link EmbeddingsRequest#inputs()}. The response carries one vector per
     * input in index order and the provider's usage, or a null usage when the provider reported
     * none (never a fabricated zero).
     *
     * @throws RuntimeException (a typed {@code GatewayException} once mapped) on provider error;
     *         the caller owns fallback and breaker handling, as for the chat verb
     */
    EmbeddingsResponse embed(EmbeddingsRequest request);
}
