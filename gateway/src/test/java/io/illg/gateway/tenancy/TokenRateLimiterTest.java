package io.illg.gateway.tenancy;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for {@link TokenRateLimiter} — two-phase (check then record) token windowing. */
class TokenRateLimiterTest {

    private final TokenRateLimiter limiter = new TokenRateLimiter();

    @Test
    void allowsUntilTheTokenBudgetIsConsumed() {
        UUID key = UUID.randomUUID();
        assertThat(limiter.withinLimit(key, 100)).isTrue();   // nothing used yet
        limiter.record(key, 60);
        assertThat(limiter.withinLimit(key, 100)).isTrue();   // 60 < 100
        limiter.record(key, 40);
        assertThat(limiter.withinLimit(key, 100)).isFalse();  // 100 >= 100
    }

    @Test
    void countsEachKeyIndependently() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        limiter.record(a, 100);
        assertThat(limiter.withinLimit(a, 100)).isFalse();
        assertThat(limiter.withinLimit(b, 100)).isTrue();
    }
}
