package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link CacheService#servableForMaxTokens} — the finish-reason-aware rule that lets a
 * cached answer be reused across {@code max_tokens} caps. {@code max_tokens} is a ceiling, not part of
 * the answer's identity, so a <em>complete</em> answer is reusable under any sufficiently large cap,
 * while a <em>truncated</em> one (cut at its own cap) is only reusable at that exact cap.
 */
class ServableForMaxTokensTest {

    private static ChatCompletionResponse response(String finishReason, Integer completionTokens) {
        Usage usage = completionTokens == null ? null : new Usage(10, completionTokens, 10 + completionTokens);
        return new ChatCompletionResponse(
                "chatcmpl-1", "chat.completion", 1_700_000_000L, "gpt-4o-mini",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "answer"), finishReason)),
                usage);
    }

    // ── complete answers (finish_reason "stop") ─────────────────────────────────────

    @Test
    void completeAnswerIsServedUnderAnyLargerCap() {
        ChatCompletionResponse complete = response("stop", 8);
        assertThat(CacheService.servableForMaxTokens(complete, 8)).isTrue();    // exactly fits
        assertThat(CacheService.servableForMaxTokens(complete, 100)).isTrue();  // room to spare
        assertThat(CacheService.servableForMaxTokens(complete, 4096)).isTrue();
    }

    @Test
    void completeAnswerIsNotServedUnderATighterCap() {
        ChatCompletionResponse complete = response("stop", 50);
        assertThat(CacheService.servableForMaxTokens(complete, 49)).isFalse();
        assertThat(CacheService.servableForMaxTokens(complete, 10)).isFalse();
    }

    @Test
    void completeAnswerIsServedWhenNoCapIsRequested() {
        assertThat(CacheService.servableForMaxTokens(response("stop", 8), null)).isTrue();
    }

    // ── truncated answers (finish_reason "length") ──────────────────────────────────

    @Test
    void truncatedAnswerIsServedOnlyAtTheSameCap() {
        ChatCompletionResponse truncated = response("length", 100);
        assertThat(CacheService.servableForMaxTokens(truncated, 100)).isTrue();   // same cap → same cut
        assertThat(CacheService.servableForMaxTokens(truncated, 500)).isFalse();  // wants more → recompute
        assertThat(CacheService.servableForMaxTokens(truncated, 50)).isFalse();   // wants less → recompute
    }

    @Test
    void truncatedAnswerIsNeverServedWhenNoCapIsRequested() {
        assertThat(CacheService.servableForMaxTokens(response("length", 100), null)).isFalse();
    }

    // ── unverified usage cannot prove a capped replay fits ────────────────────────

    @Test
    void missingOrEstimatedUsageCannotAuthorizeACappedReplay() {
        assertThat(CacheService.servableForMaxTokens(response("stop", null), 100)).isFalse();
        assertThat(CacheService.servableForMaxTokens(response("stop", null), null)).isTrue();
        assertThat(CacheService.servableForMaxTokens(response("length", null), 100)).isFalse();
        var estimated = response("stop", 8).withUsage(new dev.pointsman.gateway.api.dto.Usage(
                1, 8, 9, null, null, null, true));
        assertThat(CacheService.servableForMaxTokens(estimated, 100)).isFalse();
        assertThat(CacheReplayPolicy.shareable(null, estimated, 100)).isFalse();
        assertThat(CacheService.servableForMaxTokens(estimated, null)).isTrue();
    }
}
