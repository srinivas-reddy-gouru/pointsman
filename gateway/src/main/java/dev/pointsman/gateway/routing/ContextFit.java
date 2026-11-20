package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.registry.ContextOverflow;

/**
 * THE context-window rule, in one place because there are two gates and they must not disagree
 * (September 2026 review, the token-counting round).
 *
 * <h2>Why one implementation</h2>
 * {@link ConstraintFilter} guards the initial candidate set; {@link PipelineContext#eligible}
 * guards resolution, pre-dispatch Gate 2 and <b>every fallback hop</b>. A rule written once in the
 * filter would leave the ladder admitting what the filter refuses, which is how the request that
 * started this review reached a provider: it hopped onto a smaller model that no filter re-checked.
 * The same mistake the E(r) filter chain was built to prevent, one layer down.
 *
 * <h2>The rule</h2>
 * <ol>
 *   <li>The input alone must fit the model's input ceiling: its own {@code max_input} where the
 *       provider publishes one, else the shared window. Never derived by subtraction.</li>
 *   <li>The output the request requires must fit alongside it in the shared window. A cap the
 *       CALLER sent is required in full and never quietly shrunk; a cap the gateway assumed
 *       because none was sent is bounded by the room actually left, so a short request is not
 *       refused by a default reservation larger than the model itself.</li>
 *   <li>Under {@link ContextAdmissionPolicy#PROVIDER_COMPATIBLE}, step 2 is skipped for a model
 *       whose row declares its provider TRUNCATEs at the window, because there the over-ask is
 *       the provider's documented behaviour. Step 1 still applies: a provider that stops
 *       generating cannot truncate input it was never given room for.</li>
 * </ol>
 * An unknown window is not a refusal. Refusing on a limit nobody declared would be inventing one.
 */
public final class ContextFit {

    private ContextFit() { }

    /** Null when the request fits this model; otherwise the reason it does not, for the caller. */
    public static String violation(long promptTokens, Integer explicitOutput, long assumedOutput,
                                   Integer window, Integer maxInput, ContextOverflow overflow,
                                   ContextAdmissionPolicy policy) {
        if (maxInput != null && promptTokens > maxInput) {
            return "needs " + promptTokens + " input tokens and the model accepts " + maxInput
                    + (window == null ? "" : " (inside a " + window + "-token window)");
        }
        if (window == null) {
            return null;
        }
        if (promptTokens > window) {
            return "needs " + promptTokens + " input tokens and the window is " + window;
        }
        long required = requiredOutput(promptTokens, explicitOutput, assumedOutput, window);
        if (explicitOutput == null && required <= 0) {
            return "fills the " + window + "-token window with input, leaving no room to answer";
        }
        if (policy == ContextAdmissionPolicy.PROVIDER_COMPATIBLE && overflow == ContextOverflow.TRUNCATE) {
            return null;                                   // the provider stops at the boundary
        }
        if (promptTokens + required > window) {
            return "needs " + promptTokens + " input plus " + required + " output tokens, which is "
                    + (promptTokens + required) + " against a shared window of " + window;
        }
        return null;
    }

    /** A gateway default is an outbound bound, recomputed for each selected model. */
    public static int outputCap(Integer explicit, long assumed, long prompt,
                                Integer window, Integer maxOutput) {
        if (explicit != null) return explicit;
        long cap = requiredOutput(prompt, null, assumed, window);
        if (maxOutput != null) cap = Math.min(cap, maxOutput);
        if (cap <= 0) throw new IllegalArgumentException("No context room for an output token");
        return (int) Math.min(Integer.MAX_VALUE, cap);
    }

    /**
     * The output to require room for. An explicit cap is a contract and is returned untouched, so
     * a request that does not fit is refused rather than served with less than it asked for. An
     * assumed cap is bounded by the room left, because reserving a flat default against a model
     * smaller than the default is arithmetic nobody meant.
     */
    public static long requiredOutput(long promptTokens, Integer explicitOutput,
                                      long assumedOutput, Integer window) {
        if (explicitOutput != null) {
            return explicitOutput;
        }
        return window == null ? assumedOutput
                : Math.min(assumedOutput, Math.max(0, window - promptTokens));
    }
}
