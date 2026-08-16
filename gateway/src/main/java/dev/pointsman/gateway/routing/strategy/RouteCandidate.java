package dev.pointsman.gateway.routing.strategy;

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
 * @param deprecated   REQ-S7-02: the model's lifecycle is DEPRECATED — a <b>selection-time</b> flag the
 *                     bandit reads to deprioritize (never exclude) this arm. Stamped in {@code ModelRouter.route}
 *                     from the pinned snapshot; NEVER a reward term (REQ-S7-01). Default {@code false}.
 */
public record RouteCandidate(String id, String providerName, String model, int weight, boolean deprecated) {

    public RouteCandidate {
        if (weight <= 0) {
            weight = 1;
        }
    }

    /** Legacy shape — a candidate with no lifecycle flag yet (ACTIVE until {@link #withDeprecated} stamps it). */
    public RouteCandidate(String id, String providerName, String model, int weight) {
        this(id, providerName, model, weight, false);
    }

    /** A unit-weight candidate with the conventional {@code provider:model} id. */
    public static RouteCandidate of(String providerName, String model) {
        return new RouteCandidate(providerName + ":" + model, providerName, model, 1, false);
    }

    /** A weighted candidate with the conventional {@code provider:model} id. */
    public static RouteCandidate of(String providerName, String model, int weight) {
        return new RouteCandidate(providerName + ":" + model, providerName, model, weight, false);
    }

    /** REQ-S7-02: the same arm re-stamped with its lifecycle deprecation, for the selection-time penalty. */
    public RouteCandidate withDeprecated(boolean deprecated) {
        return new RouteCandidate(id, providerName, model, weight, deprecated);
    }
}
