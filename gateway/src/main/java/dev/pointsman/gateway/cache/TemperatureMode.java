package dev.pointsman.gateway.cache;

import java.util.Locale;

/**
 * How the cache treats requests with {@code temperature > 0} (non-deterministic sampling). Selectable
 * globally via {@code pointsman.cache.temperature-mode} (hot-reloadable through {@code /actuator/env}) and
 * overridable per request via the {@code X-Cache-Temperature-Mode} header. Resolution and the
 * probabilistic math live in {@link TemperatureCachePolicy}.
 *
 * <p>Background: at {@code temperature > 0} the model samples a different answer each call, so reusing
 * a cached one trades that variety for cost/latency. Different gateways pick different points on this
 * trade-off — see {@code docs/project/research/semantic-cache-audit.md}. These three modes make the choice explicit.
 */
public enum TemperatureMode {

    /**
     * Conservative default. The exact (L1) layer still serves byte-identical retries at any
     * temperature, but the semantic/paraphrase (L2) layer is skipped for {@code temperature > 0} —
     * a paraphrase never collapses onto a previously-sampled answer. (LiteLLM does not gate L2.)
     */
    EXACT_ONLY,

    /**
     * Cache {@code temperature > 0} in both tiers, exactly like {@code temperature = 0} (LiteLLM-style).
     * Identical and paraphrased requests both hit; maximum cost savings, no automatic variety.
     */
    FULL,

    /**
     * GPTCache-style graceful dial: a temperature-scaled fraction of reads randomly bypass the cache
     * and recompute, restoring some of the variety a high temperature asks for while still serving the
     * cache the rest of the time. Both tiers are eligible; the skip probability rises with temperature
     * (0 at {@code temp <= 0}, ~22% at 0.8, ~27% at 1.0, 100% at {@code temp >= 2}).
     */
    PROBABILISTIC;

    /**
     * Lenient parse of a config value or header: case-insensitive, accepts {@code exact-only},
     * {@code exact_only}, {@code exactonly}, etc. Returns {@code null} for blank/unknown so the caller
     * can fall back to the configured default.
     */
    public static TemperatureMode parse(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return switch (value.trim().toLowerCase(Locale.ROOT).replace('_', '-')) {
            case "exact-only", "exact", "exactonly" -> EXACT_ONLY;
            case "full", "cache-all", "all" -> FULL;
            case "probabilistic", "probability", "gptcache" -> PROBABILISTIC;
            default -> null;
        };
    }
}
