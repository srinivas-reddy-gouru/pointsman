package io.illg.gateway.tenancy;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for {@link RpmRateLimiter} — fixed-window per-key counting. */
class RpmRateLimiterTest {

    private final RpmRateLimiter limiter = new RpmRateLimiter();

    @Test
    void allowsUpToLimitThenRejects() {
        UUID key = UUID.randomUUID();
        assertThat(limiter.tryAcquire(key, 2)).isTrue();   // 1st
        assertThat(limiter.tryAcquire(key, 2)).isTrue();   // 2nd
        assertThat(limiter.tryAcquire(key, 2)).isFalse();  // 3rd exceeds limit 2
    }

    @Test
    void countsEachKeyIndependently() {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        assertThat(limiter.tryAcquire(a, 1)).isTrue();
        assertThat(limiter.tryAcquire(a, 1)).isFalse();   // a is now limited
        assertThat(limiter.tryAcquire(b, 1)).isTrue();    // b is unaffected
    }
}
