package io.illg.gateway.routing;

/**
 * Strategy that decides which provider should handle a given model name.
 *
 * <h2>Separation of concerns</h2>
 * <p>This interface owns the <em>routing decision</em> — "which provider name
 * should handle this request?" It is deliberately separate from
 * {@link LlmProvider#supports}, which is a <em>capability declaration</em> —
 * "can I technically call this model?". The distinction matters because:
 * <ul>
 *   <li>Routing policy can change (YAML config, bandit learning) without touching
 *       the provider implementations.</li>
 *   <li>Multiple providers may be capable of handling the same model
 *       (e.g. OpenAI and Azure OpenAI both serve {@code gpt-4o}); the strategy
 *       decides which one wins for a given request.</li>
 * </ul>
 *
 * <h2>Implementations</h2>
 * <ul>
 *   <li>{@link StaticRulesRouter} — YAML regex rules; ships in v0.1.</li>
 *   <li>{@code AdaptiveRouter} (Week 8) — calls the Python policy service;
 *       falls back to {@link StaticRulesRouter} when the policy service is down.</li>
 * </ul>
 *
 * <h2>Contract</h2>
 * <ul>
 *   <li>Must never return {@code null}.</li>
 *   <li>Must never throw — if routing cannot be determined, return the default
 *       provider name.</li>
 *   <li>The returned name must match a registered
 *       {@link LlmProvider#name()} value; the {@link ModelRouter} logs a warning
 *       and falls back to the first registered provider if no match is found.</li>
 * </ul>
 */
public interface RouterStrategy {

    /**
     * Select the provider name that should handle the given model.
     *
     * @param model the model name from the incoming request
     *              (e.g. {@code "gpt-4o-mini"}, {@code "claude-haiku-4-5"})
     * @return the provider name (e.g. {@code "openai"}, {@code "anthropic"},
     *         {@code "ollama"}); never {@code null}
     */
    String selectProvider(String model);
}
