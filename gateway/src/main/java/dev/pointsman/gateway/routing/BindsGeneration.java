package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import reactor.core.publisher.Flux;

/**
 * An adapter whose serialization depends on registry rows (today: the generic {@code openai_compatible} adapter, the
 * only one that sends a row's {@code reasoning_effort}). The router calls these instead of the unbound
 * {@link LlmProvider} methods whenever the request has a pinned snapshot (campaign 73, Review 72 F2). A separate
 * interface rather than default methods on {@link LlmProvider}: a code-backed adapter (or a test double) keeps its
 * existing contract untouched.
 */
public interface BindsGeneration {

    /** As {@link LlmProvider#complete}, serialized against {@code binding}'s snapshot, or refused before sending. */
    ChatCompletionResponse complete(ChatCompletionRequest request, AttemptBinding binding);

    /** As {@link LlmProvider#stream}, serialized against {@code binding}'s snapshot, or refused before sending. */
    Flux<ChatChunk> stream(ChatCompletionRequest request, AttemptBinding binding);
}
