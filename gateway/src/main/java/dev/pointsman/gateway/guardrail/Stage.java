package dev.pointsman.gateway.guardrail;

/** When a {@link Guardrail} runs: on the request before the model, or the response after it. */
public enum Stage {
    /** Inspect/transform the request before it reaches the cache or a provider. */
    INPUT,
    /** Inspect/transform the response after the provider returns, before it reaches the client. */
    OUTPUT
}
