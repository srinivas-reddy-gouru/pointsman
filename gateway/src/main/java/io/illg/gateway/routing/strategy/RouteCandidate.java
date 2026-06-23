package io.illg.gateway.routing.strategy;

/**
 * One routable target a strategy can choose: a concrete {@code (provider, model)} deployment.
 *
 * <p>A logical model name (a "model group") resolves to a list of these — e.g. the group
 * {@code chat-smart} might offer {@code openai:gpt-4o-mini}, {@code anthropic:claude-haiku-4-5}, and
 * {@code ollama:llama3.3}. The {@link RoutingStrategy} picks one; the {@code ModelRouter} executes it
 * and falls back to the others on a retryable failure.
 *
 * @param id           stable identifier for this deployment (e.g. {@code "openai:gpt-4o-mini"}); used as
 *                     the bandit arm key and in metrics/logs
 * @param providerName the {@code LlmProvider} name that serves it ({@code "openai"} / {@code "anthropic"} / …)
 * @param model        the concrete model id to send to that provider
 * @param weight       relative traffic share for weighted strategies (coerced to ≥ 1)
 */
public record RouteCandidate(String id, String providerName, String model, int weight) {

    public RouteCandidate {
        if (weight <= 0) {
            weight = 1;
        }
    }

    /** A unit-weight candidate with the conventional {@code provider:model} id. */
    public static RouteCandidate of(String providerName, String model) {
        return new RouteCandidate(providerName + ":" + model, providerName, model, 1);
    }

    /** A weighted candidate with the conventional {@code provider:model} id. */
    public static RouteCandidate of(String providerName, String model, int weight) {
        return new RouteCandidate(providerName + ":" + model, providerName, model, weight);
    }
}
