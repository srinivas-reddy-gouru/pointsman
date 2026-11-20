package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.Usage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.anthropic.api.AnthropicApi;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.openai.api.OpenAiApi;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PROMPT-CACHE ACCOUNTING: the two providers were wrong in OPPOSITE DIRECTIONS, and neither error
 * was visible from Spring AI's {@code Usage} abstraction, which carries only prompt / completion /
 * total. The cached counts live behind {@code getNativeUsage()}, an escape hatch the gateway had
 * never opened.
 *
 * <ul>
 *   <li><b>OpenAI OVERSTATED.</b> {@code cached_tokens} sits inside {@code prompt_tokens}, so the
 *       count was right and the price was wrong — discounted tokens billed at the full input
 *       rate.</li>
 *   <li><b>Anthropic UNDERSTATED, to zero.</b> {@code AnthropicChatModel.getDefaultUsage} sets
 *       {@code promptTokens = inputTokens} alone, so cache reads and creations were missing from
 *       the total entirely. Not mispriced — ABSENT. Cache-heavy Anthropic traffic was billed as
 *       though those tokens had never been sent, which is revenue-negative on exactly the traffic
 *       prompt caching exists to serve.</li>
 * </ul>
 *
 * <p>Same defect class as the streamed-tool-call billing find: a ledger input derived from a field
 * that stopped covering what it used to cover.
 */
class PromptCacheUsageTest {

    // ── OpenAI: cached tokens are INSIDE prompt_tokens ────────────────────────

    private static DefaultUsage openAi(int prompt, int completion, Integer cached) {
        var details = cached == null ? null : new OpenAiApi.Usage.PromptTokensDetails(null, cached);
        var nativeUsage = new OpenAiApi.Usage(completion, prompt, prompt + completion, details, null);
        return new DefaultUsage(prompt, completion, prompt + completion, nativeUsage);
    }

    @Test
    @DisplayName("OpenAI: the cached share is surfaced and the total is unchanged")
    void openAiCachedTokensAreSurfaced() {
        Usage usage = OpenAiDtoMapper.usageOf(openAi(1000, 50, 800));

        assertThat(usage.promptTokens())
                .as("OpenAI's prompt_tokens already included the cached tokens - the COUNT was "
                        + "never wrong here, only the price")
                .isEqualTo(1000);
        assertThat(usage.cacheReadTokens()).isEqualTo(800);
        assertThat(usage.uncachedPromptTokens()).isEqualTo(200);
        assertThat(usage.cacheWriteTokens())
                .as("OpenAI bills cache population as ordinary input - there is no write bucket "
                        + "to invent")
                .isNull();
        assertThat(usage.wroteCache()).isFalse();
    }

    @Test
    @DisplayName("OpenAI: no caching reports exactly the pre-change shape")
    void openAiWithoutCachingIsUnchanged() {
        Usage usage = OpenAiDtoMapper.usageOf(openAi(1000, 50, null));

        assertThat(usage.promptTokens()).isEqualTo(1000);
        assertThat(usage.cacheReadTokens()).isNull();
        assertThat(usage.uncachedPromptTokens())
                .as("absent, not zero - an uncached call must serialise byte-identically to before")
                .isNull();
    }

    // ── Anthropic: the buckets were OUTSIDE the total ─────────────────────────

    private static DefaultUsage anthropic(int input, int output, Integer read, Integer creation) {
        var nativeUsage = new AnthropicApi.Usage(input, output, creation, read);
        // Exactly what AnthropicChatModel.getDefaultUsage builds: promptTokens = inputTokens ALONE.
        return new DefaultUsage(input, output, input + output, nativeUsage);
    }

    @Test
    @DisplayName("Anthropic: cache reads were billed as NOTHING - now they are in the total")
    void anthropicCacheReadsEnterTheTotal() {
        Usage usage = OpenAiDtoMapper.usageOf(anthropic(200, 50, 800, null));   // sanity: wrong mapper
        assertThat(usage.cacheReadTokens())
                .as("the OpenAI mapper must not recognise an Anthropic native usage - each adapter "
                        + "reads only its own provider's shape")
                .isNull();

        Usage real = AnthropicProvider.usageOf(anthropic(200, 50, 800, null));
        assertThat(real.promptTokens())
                .as("BEHAVIOUR CHANGE: 200 before (input alone), 1000 now (input + cache read). "
                        + "The 800 cached tokens were previously absent from the ledger entirely")
                .isEqualTo(1000);
        assertThat(real.uncachedPromptTokens())
                .as("the previous number stays available so a caller can reproduce the old value")
                .isEqualTo(200);
        assertThat(real.cacheReadTokens()).isEqualTo(800);
        assertThat(real.totalTokens()).isEqualTo(1050);
    }

    @Test
    @DisplayName("Anthropic: a cache WRITE is counted and flagged for the reward term")
    void anthropicCacheWritesAreCountedAndFlagged() {
        Usage usage = AnthropicProvider.usageOf(anthropic(200, 50, null, 900));

        assertThat(usage.promptTokens()).isEqualTo(1100);
        assertThat(usage.cacheWriteTokens()).isEqualTo(900);
        assertThat(usage.wroteCache())
                .as("this is the signal the bandit's cost component stands down on - a cache write "
                        + "is an amortised investment a single-decision reward cannot value")
                .isTrue();
    }

    @Test
    @DisplayName("Anthropic: no caching reports exactly the pre-change numbers")
    void anthropicWithoutCachingIsUnchanged() {
        Usage usage = AnthropicProvider.usageOf(anthropic(200, 50, null, null));

        assertThat(usage.promptTokens())
                .as("traffic that uses no caching must see no change at all")
                .isEqualTo(200);
        assertThat(usage.totalTokens()).isEqualTo(250);
        assertThat(usage.cacheReadTokens()).isNull();
        assertThat(usage.cacheWriteTokens()).isNull();
    }

    @Test
    @DisplayName("the documented invariant holds on both providers: uncached + read + write == prompt")
    void theCompositionInvariantHolds() {
        Usage openAi = OpenAiDtoMapper.usageOf(openAi(1000, 10, 800));
        assertThat(nz(openAi.uncachedPromptTokens()) + nz(openAi.cacheReadTokens())
                + nz(openAi.cacheWriteTokens())).isEqualTo(openAi.promptTokens());

        Usage anthropic = AnthropicProvider.usageOf(anthropic(200, 10, 800, 900));
        assertThat(nz(anthropic.uncachedPromptTokens()) + nz(anthropic.cacheReadTokens())
                + nz(anthropic.cacheWriteTokens()))
                .as("the DTO documents this as an invariant, so it is asserted rather than trusted")
                .isEqualTo(anthropic.promptTokens());
    }

    private static int nz(Integer i) {
        return i == null ? 0 : i;
    }
}
