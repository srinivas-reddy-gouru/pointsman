package dev.pointsman.gateway.cache;

import java.util.Locale;

/**
 * How the L2 semantic layer treats <strong>multi-turn conversation context</strong> — i.e. what text
 * is embedded for similarity and how prior turns scope the match. Selectable via
 * {@code pointsman.cache.context-mode} (hot-reloadable through {@code /actuator/env}) and overridable per
 * request via the {@code X-Cache-Context-Mode} header. Resolution lives in {@link ContextCachePolicy};
 * the per-mode embed/scope decision lives in {@link ContextResolver}.
 *
 * <p>The first three modes are Java-native and add ~0 latency/memory. The last two mirror GPTCache's
 * {@code SummarizationContextProcess} / {@code SelectiveContextProcess}: they call the policy-service to
 * condense the whole conversation with a model, trading latency + memory for fuzzy multi-turn matching.
 * See {@code docs/semantic-cache.md} §3.5 and {@code docs/project/research/semantic-cache-audit.md} for the trade-offs.
 */
public enum ContextMode {

    /**
     * Default. Embed only the latest user turn; pin the prior turns <em>exactly</em> (hash) in the L2
     * scope. Correct and free, but a multi-turn follow-up only hits another session when the earlier
     * turns are byte-identical. (What the gateway shipped before context-mode existed.)
     */
    EXACT_PREFIX,

    /**
     * Embed only the latest user turn and <em>ignore</em> prior turns entirely (GPTCache's default
     * {@code last_content}). Maximum fuzziness on the question; risks context-loss false hits when the
     * same final words mean different things in different conversations. Free.
     */
    LAST_TURN,

    /**
     * Embed the latest user turn; scope by a hash of only the <em>last N</em> prior turns
     * ({@code pointsman.cache.context.recent-window-turns}). A cheap middle ground: stale old history stops
     * fragmenting buckets while recent context still disambiguates. Free.
     */
    RECENT_WINDOW,

    /**
     * Embed a model-generated <em>summary</em> of the whole conversation (GPTCache
     * {@code SummarizationContextProcess}, default {@code facebook/bart-large-cnn}). Fuzzy multi-turn
     * matching across similar (not identical) histories. Adds the summarizer's memory + per-request
     * latency; processed by the policy-service. Falls back to {@link #EXACT_PREFIX} if unavailable.
     */
    SUMMARIZE,

    /**
     * Embed a model-<em>compressed</em> form of the whole conversation (GPTCache
     * {@code SelectiveContextProcess}: importance pruning via the {@code selective_context} library).
     * Like {@link #SUMMARIZE} but keeps the surviving original tokens rather than a paraphrase.
     * Processed by the policy-service; falls back to {@link #EXACT_PREFIX} if unavailable.
     */
    SELECTIVE;

    /** Whether this mode delegates context condensation to the policy-service (a model call). */
    public boolean isModelBacked() {
        return this == SUMMARIZE || this == SELECTIVE;
    }

    /**
     * Lenient parse of a config value or header: case-insensitive, accepts {@code exact-prefix},
     * {@code exact_prefix}, {@code last-turn}, etc. Returns {@code null} for blank/unknown so the caller
     * can fall back to the configured default.
     */
    public static ContextMode parse(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return switch (value.trim().toLowerCase(Locale.ROOT).replace('_', '-')) {
            case "exact-prefix", "exact", "prefix" -> EXACT_PREFIX;
            case "last-turn", "last", "last-content" -> LAST_TURN;
            case "recent-window", "recent", "window" -> RECENT_WINDOW;
            case "summarize", "summary", "summarization" -> SUMMARIZE;
            case "selective", "select", "selective-context" -> SELECTIVE;
            default -> null;
        };
    }
}
