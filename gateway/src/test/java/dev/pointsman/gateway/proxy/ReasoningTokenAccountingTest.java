package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.registry.QuirkSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.openai.api.OpenAiApi;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * REASONING-TOKEN ACCOUNTING: two usage dialects, verified live across three vendors (Test A,
 * 2026-08-23), and one rule cannot serve both.
 *
 * <ul>
 *   <li><b>Included</b> (DeepSeek, Kimi - and OpenAI's own choice): reasoning is inside
 *       {@code completion_tokens}; prompt + completion == total and the books balance. The
 *       unquirked path must be a byte-identical no-op here.</li>
 *   <li><b>Excluded</b> (Grok): reasoning is folded only into {@code total_tokens}. Measured
 *       live: prompt 194, completion 1, total 334 - cost computed from prompt and completion
 *       missed 139 tokens, 41 percent.</li>
 * </ul>
 *
 * <p>The fixtures replay the measured shapes. The fold normalizes the excluded dialect into the
 * included one (the same ruling as the Anthropic prompt-cache normalization: one field, one
 * meaning), so every downstream consumer - ledger, budgets, the bandit's cost signal, the
 * client's own arithmetic - inherits the correction from one seam.
 *
 * <p>This class is also the NAMED vendor census the adapter sources may not carry
 * (NoVendorBranchingTest): included dialect = DeepSeek, Kimi (and OpenAI itself); excluded
 * dialect = Grok. Pricing band, checked per vendor rather than assumed: xAI's published API
 * pricing bills reasoning tokens at the OUTPUT rate, so folding into completion_tokens prices
 * them at the vendor's own band.
 */
class ReasoningTokenAccountingTest {

    private static final QuirkSet.ReasoningTokens EXCLUDED =
            QuirkSet.ReasoningTokens.EXCLUDED_FROM_COMPLETION;

    /** OpenAI-wire native usage; ctor order in the 1.1.0 jar is (completion, prompt, total, ...). */
    private static DefaultUsage wire(int prompt, int completion, int total, Integer reasoningDetail) {
        var details = reasoningDetail == null ? null
                : new OpenAiApi.Usage.CompletionTokenDetails(reasoningDetail, null, null, null);
        var nativeUsage = new OpenAiApi.Usage(completion, prompt, total, null, details);
        return new DefaultUsage(prompt, completion, total, nativeUsage);
    }

    @Test
    @DisplayName("included dialect (the default): the Kimi live shape passes through untouched")
    void includedDialectIsANoOp() {
        // Kimi's live curl, 2026-08-23: 9 prompt, 42 completion (reasoning inside), 51 total.
        Usage usage = OpenAiDtoMapper.usageOf(wire(9, 42, 51, null));

        assertThat(usage.promptTokens()).isEqualTo(9);
        assertThat(usage.completionTokens())
                .as("reasoning already lives inside completion_tokens - folding here would "
                        + "double-count")
                .isEqualTo(42);
        assertThat(usage.totalTokens()).isEqualTo(51);
        assertThat(usage.promptTokens() + usage.completionTokens())
                .as("the included dialect's sum invariant")
                .isEqualTo(usage.totalTokens());
    }

    @Test
    @DisplayName("excluded dialect: the measured Grok shape folds 139 reasoning tokens into completion")
    void excludedDialectFoldsReportedReasoning() {
        // Grok's live measurement: prompt 194, completion 1, total 334, reasoning 139 - the
        // 41 percent undercount this quirk exists to close.
        Usage usage = OpenAiDtoMapper.usageOf(wire(194, 1, 334, 139), EXCLUDED);

        assertThat(usage.completionTokens())
                .as("1 visible + 139 reasoning: the tokens the vendor bills at the output rate")
                .isEqualTo(140);
        assertThat(usage.promptTokens()).isEqualTo(194);
        assertThat(usage.totalTokens()).isEqualTo(334);
        assertThat(usage.promptTokens() + usage.completionTokens())
                .as("post-fold the excluded dialect satisfies the included dialect's invariant - "
                        + "that is what normalizing means")
                .isEqualTo(usage.totalTokens());
    }

    @Test
    @DisplayName("the reported detail wins over the derived remainder when they disagree")
    void reportedDetailWinsOverDerivedRemainder() {
        // detail says 100, total-minus-visible says 139: the provider's own count is the source
        // of truth; the remainder is only the fallback. (This pin also proves the fold reads the
        // real reasoning_tokens component - a wrong record position would read null and fall
        // back to 139.)
        Usage usage = OpenAiDtoMapper.usageOf(wire(194, 1, 334, 100), EXCLUDED);

        assertThat(usage.completionTokens()).isEqualTo(101);
    }

    @Test
    @DisplayName("excluded dialect without completion_tokens_details derives the fold from total")
    void excludedDialectDerivesFromTotalWhenDetailAbsent() {
        Usage usage = OpenAiDtoMapper.usageOf(wire(194, 1, 334, null), EXCLUDED);

        assertThat(usage.completionTokens())
                .as("total - prompt - completion = 139: the books must balance even when the "
                        + "provider omits the detail breakdown")
                .isEqualTo(140);
        assertThat(usage.totalTokens()).isEqualTo(334);
    }

    @Test
    @DisplayName("balanced books fold nothing: a non-reasoning response on a quirked row is untouched")
    void balancedBooksFoldNothing() {
        Usage usage = OpenAiDtoMapper.usageOf(wire(194, 1, 195, null), EXCLUDED);

        assertThat(usage.completionTokens())
                .as("prompt + completion == total already - there is no hidden remainder")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("a provider reporting total below prompt + completion is clamped, never negative")
    void underReportedTotalIsClampedNotNegative() {
        Usage usage = OpenAiDtoMapper.usageOf(wire(194, 1, 100, null), EXCLUDED);

        assertThat(usage.completionTokens())
                .as("nonsense books are forwarded, not amplified - the derived fold clamps at zero")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("the fold composes with prompt-cache accounting: independent buckets, both applied")
    void foldComposesWithCacheReadAccounting() {
        var promptDetails = new OpenAiApi.Usage.PromptTokensDetails(null, 800);
        var completionDetails = new OpenAiApi.Usage.CompletionTokenDetails(199, null, null, null);
        var nativeUsage = new OpenAiApi.Usage(1, 1000, 1200, promptDetails, completionDetails);
        Usage usage = OpenAiDtoMapper.usageOf(new DefaultUsage(1000, 1, 1200, nativeUsage), EXCLUDED);

        assertThat(usage.completionTokens()).as("completion side: 1 + 199 reasoning").isEqualTo(200);
        assertThat(usage.cacheReadTokens()).as("prompt side: the cached share").isEqualTo(800);
        assertThat(usage.uncachedPromptTokens()).isEqualTo(200);
        assertThat(usage.promptTokens() + usage.completionTokens()).isEqualTo(usage.totalTokens());
    }
}
