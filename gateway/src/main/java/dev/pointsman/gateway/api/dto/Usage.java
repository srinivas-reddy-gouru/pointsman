package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Token usage for one completion.
 *
 * <h2>Prompt-cache breakdown</h2>
 * <p>Providers bill a cached prompt read at a fraction of the input rate and a cache WRITE at a
 * premium, so "prompt tokens" is not one price. The three nullable components make the split
 * inspectable instead of folded away, and they satisfy the invariant
 *
 * <pre>prompt_tokens = uncached_prompt_tokens + cache_read_tokens + cache_write_tokens</pre>
 *
 * <p>on every provider that reports any of them. A caller who wants a single number keeps using
 * {@code prompt_tokens}; a caller reconciling against a provider invoice needs the parts.
 *
 * <h2>The two providers did NOT mean the same thing, and now they do</h2>
 * <p>Read from the adapters rather than the API docs, because the adapter is what the gateway
 * consumes:
 * <ul>
 *   <li><b>OpenAI</b> reports {@code prompt_tokens_details.cached_tokens} INSIDE
 *       {@code prompt_tokens}. Spring AI passes {@code prompt_tokens} through unchanged, so the
 *       total was always right and only the price was wrong.</li>
 *   <li><b>Anthropic</b> reports {@code cache_creation_input_tokens} and
 *       {@code cache_read_input_tokens} as separate top-level fields, and
 *       {@code AnthropicChatModel.getDefaultUsage} sets {@code promptTokens = inputTokens} ALONE.
 *       Both cache buckets were therefore missing from the total entirely — not mispriced,
 *       ABSENT — so cache-heavy Anthropic traffic was billed as though those tokens never
 *       existed.</li>
 * </ul>
 *
 * <p><b>BEHAVIOUR CHANGE (v0.x), deliberate:</b> Anthropic {@code prompt_tokens} now INCLUDES cache
 * reads and creations, matching OpenAI's semantics. It previously excluded both, which understated
 * billed tokens. The ruling: a field that means different things per provider is a worse defect
 * than a field that changes value once, in a gateway whose premise is one API across providers.
 * The previous Anthropic number is still available as {@link #uncachedPromptTokens()}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Usage(
    @JsonProperty("prompt_tokens")     int promptTokens,
    @JsonProperty("completion_tokens") int completionTokens,
    @JsonProperty("total_tokens")      int totalTokens,

    /** Prompt tokens billed at the ordinary input rate — neither read from nor written to cache. */
    @JsonProperty("uncached_prompt_tokens") Integer uncachedPromptTokens,

    /** Prompt tokens served from the provider's cache, billed at a fraction of the input rate. */
    @JsonProperty("cache_read_tokens") Integer cacheReadTokens,

    /** Prompt tokens written INTO the provider's cache, billed at a premium over input. Null on
     *  providers with no separate write concept (OpenAI bills cache population as ordinary input). */
    @JsonProperty("cache_write_tokens") Integer cacheWriteTokens,

    /** Gateway estimate, never a claim that the provider reported these numbers. */
    @JsonProperty("x_pointsman_estimated") Boolean estimated,

    /**
     * Why the provider's own usage was NOT trusted (null when it was): a closed reason code and the native integers
     * that conflict, never provider text (native usage trust, 20 October 2026). Set only together with
     * {@code estimated}: the counts above are then the gateway's conservative booking, not a provider report, so the
     * ledger records ESTIMATED and the learner receives no cost from them. See {@code NativeUsageCapture}.
     */
    @JsonProperty("x_pointsman_usage_unverified") String unverified,

    /**
     * AO-R2 (trust completion, 20 Oct 2026): the MONEY an untrusted booking may never settle below - the physical
     * attempt's admitted reservation - carried with the booked counts so the one pricing function
     * ({@code UsageCosts.cost}) applies it for every consumer (dispatch row, per-attempt reconcile, ledger row, rule
     * counters). Set only by {@code NativeUsageCapture.floorToAdmitted}, only on an untrusted usage; never serialized
     * (it is the gateway's booking rule, not part of the usage a client or a cache sees). Null everywhere else.
     */
    @JsonIgnore java.math.BigDecimal bookingFloorUsd
) {
    /** The trust-era shape without a booking floor: every builder outside the floor itself. */
    public Usage(int promptTokens, int completionTokens, int totalTokens, Integer uncachedPromptTokens,
                 Integer cacheReadTokens, Integer cacheWriteTokens, Boolean estimated, String unverified) {
        this(promptTokens, completionTokens, totalTokens, uncachedPromptTokens, cacheReadTokens, cacheWriteTokens,
                estimated, unverified, null);
    }

    /** The pre-trust shape: every existing builder (and the gateway estimate) carries no unverified reason. */
    public Usage(int promptTokens, int completionTokens, int totalTokens, Integer uncachedPromptTokens,
                 Integer cacheReadTokens, Integer cacheWriteTokens, Boolean estimated) {
        this(promptTokens, completionTokens, totalTokens, uncachedPromptTokens, cacheReadTokens, cacheWriteTokens,
                estimated, null, null);
    }

    public Usage(int promptTokens, int completionTokens, int totalTokens,
                 Integer uncachedPromptTokens, Integer cacheReadTokens, Integer cacheWriteTokens) {
        this(promptTokens, completionTokens, totalTokens, uncachedPromptTokens, cacheReadTokens,
                cacheWriteTokens, null, null, null);
    }

    /** These counts, marked as the gateway's booking of a provider usage it could not trust: estimated + the reason. */
    public Usage unverifiedBecause(String reason) {
        return new Usage(promptTokens, completionTokens, totalTokens, uncachedPromptTokens, cacheReadTokens,
                cacheWriteTokens, Boolean.TRUE, reason, null);
    }

    /** Whether the provider reported this usage but the gateway could not trust it. */
    public boolean untrusted() {
        return unverified != null;
    }

    /** The pre-cache-awareness shape: no breakdown reported. Every internal builder still uses it. */
    public Usage(int promptTokens, int completionTokens, int totalTokens) {
        this(promptTokens, completionTokens, totalTokens, null, null, null);
    }

    /** Whether this request wrote a cache entry — the signal the bandit's cost term stands down on. */
    public boolean wroteCache() {
        return cacheWriteTokens != null && cacheWriteTokens > 0;
    }
}
