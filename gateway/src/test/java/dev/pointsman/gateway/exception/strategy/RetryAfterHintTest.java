package dev.pointsman.gateway.exception.strategy;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The provider's ask, read from headers - one pin per signalling style the five configured
 * vendors use, plus the rulings: explicit beats reset, earliest reset wins, nothing usable is
 * empty (never a guess).
 */
class RetryAfterHintTest {

    private static final Instant NOW = Instant.parse("2026-09-01T12:00:00Z");

    private static HttpHeaders headers(String... kv) {
        HttpHeaders h = new HttpHeaders();
        for (int i = 0; i < kv.length; i += 2) {
            h.add(kv[i], kv[i + 1]);
        }
        return h;
    }

    @Test
    void retryAfterInSecondsIsTheAsk() {
        // OpenAI and Anthropic both: whole seconds
        assertThat(RetryAfterHint.from(headers("Retry-After", "20"), NOW))
                .contains(Duration.ofSeconds(20));
    }

    @Test
    void retryAfterAsAnHttpDateIsRelativeToNow() {
        assertThat(RetryAfterHint.from(headers("Retry-After", "Tue, 01 Sep 2026 12:00:45 GMT"), NOW))
                .contains(Duration.ofSeconds(45));
    }

    @Test
    void azureRetryAfterMsIsRead() {
        assertThat(RetryAfterHint.from(headers("retry-after-ms", "2500"), NOW))
                .contains(Duration.ofMillis(2500));
    }

    @Test
    void openAiResetHeadersAreGoDurations() {
        assertThat(RetryAfterHint.goDuration("6m0s")).contains(Duration.ofMinutes(6));
        assertThat(RetryAfterHint.goDuration("1s")).contains(Duration.ofSeconds(1));
        assertThat(RetryAfterHint.goDuration("250ms")).contains(Duration.ofMillis(250));
        assertThat(RetryAfterHint.goDuration("1h2m3.5s")).contains(Duration.ofMillis(3_723_500));
        assertThat(RetryAfterHint.goDuration("soon")).isEmpty();
    }

    @Test
    void anthropicResetHeadersAreRfc3339Instants() {
        // Observed live on a 200: anthropic-ratelimit-requests-reset: <RFC 3339>
        assertThat(RetryAfterHint.from(
                headers("anthropic-ratelimit-tokens-reset", "2026-09-01T12:00:30Z"), NOW))
                .contains(Duration.ofSeconds(30));
    }

    @Test
    void theExplicitAskBeatsAnyResetHeader() {
        // Anthropic documents that retry-after aligns with the exceeded dimension's reset; when
        // both are present the explicit ask is the one to honour.
        assertThat(RetryAfterHint.from(headers(
                "retry-after", "12",
                "anthropic-ratelimit-requests-reset", "2026-09-01T12:05:00Z"), NOW))
                .contains(Duration.ofSeconds(12));
    }

    @Test
    void theEarliestResetWinsWhenNothingExplicitWasSaid() {
        // OpenAI: requests reset in 1s, tokens in 6m; a probe at 1s costs at most one more 429
        // and re-learns the wait, a probe at 6m idles a key that may have been free for 5m59s.
        assertThat(RetryAfterHint.from(headers(
                "x-ratelimit-reset-requests", "1s",
                "x-ratelimit-reset-tokens", "6m0s"), NOW))
                .contains(Duration.ofSeconds(1));
    }

    @Test
    void nothingUsableIsEmptyNeverAGuess() {
        assertThat(RetryAfterHint.from(null, NOW)).isEmpty();
        assertThat(RetryAfterHint.from(new HttpHeaders(), NOW)).isEmpty();
        assertThat(RetryAfterHint.from(headers("Retry-After", "later"), NOW)).isEmpty();
        assertThat(RetryAfterHint.from(headers("Retry-After", "0"), NOW)).isEmpty();
        assertThat(RetryAfterHint.from(headers("Retry-After", "-5"), NOW)).isEmpty();
        assertThat(RetryAfterHint.from(
                headers("anthropic-ratelimit-tokens-reset", "2026-09-01T11:59:00Z"), NOW))
                .as("a reset already in the past is no wait at all").isEmpty();
    }

    @Test
    void anAbsurdAskIsReportedVerbatimHereAndClampedOnlyWhereTheCooldownIsWritten() {
        assertThat(RetryAfterHint.from(headers("Retry-After", "21600"), NOW))
                .contains(Duration.ofHours(6));
    }
}
