package dev.pointsman.gateway.cache;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for the refresh-on-hit max-age cap ({@link SemanticCache#capRefresh}). Time is passed in,
 * so the bound is verified deterministically without waiting.
 */
class SemanticCacheMaxAgeTest {

    private static final Duration BASE = Duration.ofHours(24);
    private static final long NOW = 1_000_000_000_000L;
    private static final long MAX_AGE = Duration.ofHours(168).toMillis(); // 7 days

    @Test
    void capDisabledReturnsBaseTtl() {
        assertThat(SemanticCache.capRefresh(BASE, NOW, 0L, NOW)).isEqualTo(BASE);
    }

    @Test
    void unknownBirthReturnsBaseTtl() {
        assertThat(SemanticCache.capRefresh(BASE, 0L, MAX_AGE, NOW)).isEqualTo(BASE);
    }

    @Test
    void wellWithinMaxAgeSlidesByTheFullTtl() {
        long bornOneHourAgo = NOW - Duration.ofHours(1).toMillis();
        assertThat(SemanticCache.capRefresh(BASE, bornOneHourAgo, MAX_AGE, NOW)).isEqualTo(BASE);
    }

    @Test
    void nearMaxAgeClampsTheSlideToTheRemainingWindow() {
        // born 167h ago, max-age 168h → only 1h of headroom left, less than the 24h base TTL
        long born = NOW - Duration.ofHours(167).toMillis();
        Duration capped = SemanticCache.capRefresh(BASE, born, MAX_AGE, NOW);
        assertThat(capped).isEqualTo(Duration.ofHours(1));
    }

    @Test
    void pastMaxAgeExpiresImmediately() {
        long born = NOW - Duration.ofHours(200).toMillis(); // older than the 168h cap
        assertThat(SemanticCache.capRefresh(BASE, born, MAX_AGE, NOW)).isEqualTo(Duration.ZERO);
    }
}
