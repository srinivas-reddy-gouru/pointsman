package io.illg.gateway.routing;

import io.illg.gateway.api.dto.ChatChunk;
import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import reactor.core.publisher.Flux;

/**
 * Common contract for every upstream LLM provider adapter.
 *
 * <p>Each implementation wraps one Spring AI {@code ChatModel} bean, translates
 * our OpenAI-shaped DTOs into Spring AI {@link org.springframework.ai.chat.prompt.Prompt}s,
 * and maps the results back into our DTO layer.
 *
 * <p>The gateway currently ships three concrete implementations:
 * <ul>
 *   <li>{@code OpenAiProvider}  — handles {@code gpt-*}, {@code o1-*}, {@code o3-*} models</li>
 *   <li>{@code AnthropicProvider} — handles {@code claude-*} models</li>
 *   <li>{@code OllamaProvider}  — handles locally-served open-source models</li>
 * </ul>
 */
public interface LlmProvider {

    /** Short identifier used in logs, metrics tags, and Resilience4j instance keys. */
    String name();

    /**
     * Returns {@code true} if this provider is the natural home for the given model name.
     * The {@link ModelRouter} calls this to select the primary provider.
     */
    boolean supports(String model);

    /**
     * Execute a non-streaming chat-completion request.
     *
     * @throws RuntimeException (or a subclass) on provider error — the caller is
     *         responsible for fallback / circuit-breaker handling.
     */
    ChatCompletionResponse complete(ChatCompletionRequest request);

    /**
     * Execute a streaming chat-completion request.
     * The returned {@link Flux} emits one {@link ChatChunk} per token fragment
     * and completes normally; errors are propagated as Reactor errors.
     */
    Flux<ChatChunk> stream(ChatCompletionRequest request);
}
