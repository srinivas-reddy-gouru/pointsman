package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import reactor.core.publisher.Flux;

/**
 * Common contract for every upstream LLM provider adapter.
 *
 * <p>Each implementation wraps one Spring AI {@code ChatModel} bean, translates
 * the gateway's internal DTOs into Spring AI {@link org.springframework.ai.chat.prompt.Prompt}s,
 * calls the upstream provider, and maps the result back to the gateway's DTO layer.
 * The DTOs follow the OpenAI wire format at the HTTP boundary so clients see a
 * consistent shape regardless of which provider handled the request.
 *
 * <p>The gateway currently ships three concrete implementations:
 * <ul>
 *   <li>{@code OpenAiProvider}  — handles {@code gpt-*}, {@code o1-*}, {@code o3-*},
 *       {@code chatgpt-*} models via {@code api.openai.com}</li>
 *   <li>{@code AnthropicProvider} — handles {@code claude-*} models via
 *       {@code api.anthropic.com}</li>
 *   <li>{@code OllamaProvider}  — handles locally-served open-source models
 *       ({@code llama*}, {@code mistral*}, {@code phi*}, {@code gemma*}, etc.)
 *       via a local Ollama server</li>
 * </ul>
 *
 * <p>New providers can be added by implementing this interface and annotating with
 * {@code @Service} — the {@link ModelRouter} discovers all implementations via
 * Spring's {@code List<LlmProvider>} injection.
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

    /**
     * What this adapter can honour when a registry row declares it (review slice 4, 8.7). The
     * default believes the row - right for the generic OpenAI-compatible adapter and the OpenAI
     * adapter, which map tools, tool results and image parts. An adapter whose mapper does not
     * carry a feature declares so here, and the write door and the registry reader read it; the
     * vocabulary is the adapter's own, never a list typed into a validator.
     */
    default dev.pointsman.gateway.registry.AdapterCapabilities capabilities() {
        return dev.pointsman.gateway.registry.AdapterCapabilities.UNCONSTRAINED;
    }

    /**
     * The request controls (by OpenAI wire name, ruling R5) this adapter has no way to forward.
     * Read BEFORE the ladder by {@link RequestControlFilter}, so a candidate that cannot honour
     * the request is never attempted and a hop never lands on it; the adapter also refuses at
     * prompt build as the last line. Empty for the OpenAI-compatible adapters, which carry every
     * implemented control.
     */
    default java.util.Set<String> unsupportedRequestControls() {
        return java.util.Set.of();
    }
}
