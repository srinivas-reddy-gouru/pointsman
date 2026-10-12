package dev.pointsman.gateway.registry;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Generation settings a MODEL ROW fixes for every request it serves (campaign 71). Today there is one:
 * {@code reasoning_effort}, a scalar in the row's capabilities.
 *
 * <p>Why on the model row and not on the request: a quality-guarded group routes the same request to models that
 * cannot all honour a request-level effort (the Anthropic baseline cannot), and the quality evidence binds the model
 * row through its registry digest ({@code quality.policy.RegistryDigests}, which hashes the capability map). An effort
 * declared on the row is therefore part of the identity that calibration evaluated and serving re-checks. Changing it
 * changes the digest, and evidence bound to the old value stops qualifying. A request-level {@code reasoning_effort}
 * stays refused ({@code ChatCompletionRequest}).
 *
 * <p>Scope: served only by {@code openai_compatible} provider rows, where {@code OpenAiDtoMapper} sends it as the Chat
 * Completions {@code reasoning_effort} field. Any other adapter cannot carry it. The admin write door refuses such a
 * declaration, and the registry reader strips one that exists anyway (counted), so it is never silently ignored.
 * Accepted values are a closed set; the upstream model must support the chosen value (an unsupported value is the
 * provider's 400, a typed error, never a silent drop).
 */
public final class GenerationControls {

    public static final String REASONING_EFFORT = "reasoning_effort";
    /**
     * The accepted values. {@code none} (campaign 73) is the no-reasoning setting some providers accept (xAI grok-4.3,
     * DeepSeek, newer OpenAI models): on xAI it is the only setting whose billable output the request limit bounds
     * ({@code max_completion_tokens} excludes reasoning there). A model that does not accept a value refuses it (typed
     * 400); the gateway never translates one provider's vocabulary into another's.
     */
    public static final Set<String> REASONING_EFFORTS = Set.of("none", "minimal", "low", "medium", "high");
    public static final String CARRYING_ADAPTER = "openai_compatible";

    private GenerationControls() {
    }

    /** Whether a capability value is an accepted effort (exact, lower-case, no whitespace). */
    public static boolean validEffort(Object value) {
        return value instanceof String s && REASONING_EFFORTS.contains(s);
    }

    /** Whether an adapter type can carry a declared effort. */
    public static boolean carriedBy(String adapterType) {
        return adapterType != null && CARRYING_ADAPTER.equals(adapterType.trim().toLowerCase(Locale.ROOT));
    }

    /** The effort a model entry declares, or null. The reader has already removed invalid or uncarried values. */
    public static String reasoningEffort(RegistrySnapshot.ModelEntry entry) {
        if (entry == null || entry.capabilities() == null) {
            return null;
        }
        Object v = entry.capabilities().get(REASONING_EFFORT);
        return validEffort(v) ? (String) v : null;
    }

    /**
     * The generation component of a model's response-cache identity: empty when the row fixes nothing, so existing
     * cache keys are unchanged. Otherwise {@code reasoning_effort=<value>}, so a row whose effort changes never serves an
     * answer generated under the previous setting.
     */
    public static String cacheIdentity(RegistrySnapshot.ModelEntry entry) {
        String effort = reasoningEffort(entry);
        return effort == null ? "" : REASONING_EFFORT + "=" + effort;
    }

    /**
     * Campaign 73 (Review 72 F2): whether two snapshots' rows for one model describe the SAME generation configuration -
     * the fields the quality registry digest binds (provider, id, family, context, output and input limits, the whole
     * capability map, effort included). An attempt bound to one and serialized against the other is refused.
     */
    public static boolean sameGenerationIdentity(RegistrySnapshot.ModelEntry a, RegistrySnapshot.ModelEntry b) {
        if (a == b) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        return java.util.Objects.equals(a.provider(), b.provider()) && java.util.Objects.equals(a.modelId(), b.modelId())
                && java.util.Objects.equals(a.family(), b.family())
                && java.util.Objects.equals(a.contextWindow(), b.contextWindow())
                && java.util.Objects.equals(a.maxOutput(), b.maxOutput())
                && java.util.Objects.equals(a.maxInput(), b.maxInput())
                && java.util.Objects.equals(a.capabilities(), b.capabilities());
    }

    /** The capabilities without the effort (reader-side strip). */
    public static Map<String, Object> withoutEffort(Map<String, Object> capabilities) {
        Map<String, Object> copy = new java.util.LinkedHashMap<>(capabilities);
        copy.remove(REASONING_EFFORT);
        return copy;
    }
}
