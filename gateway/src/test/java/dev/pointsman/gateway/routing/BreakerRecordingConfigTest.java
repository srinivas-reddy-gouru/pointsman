package dev.pointsman.gateway.routing;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import dev.pointsman.gateway.exception.ContextWindowExceededException;
import dev.pointsman.gateway.exception.RateLimitException;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the retryable-only breaker recording: a non-retryable fault must not cool a deployment down,
 * while a retryable one does (the {@link BreakerRecordingConfig#isRetryableFault} predicate, and its
 * effect on a real {@link CircuitBreaker}).
 */
class BreakerRecordingConfigTest {

    private static CircuitBreakerConfig config() {
        return CircuitBreakerConfig.custom()
                .slidingWindowSize(4)
                .minimumNumberOfCalls(4)
                .failureRateThreshold(50f)
                .recordException(BreakerRecordingConfig::isRetryableFault)
                .build();
    }

    private static void fail(CircuitBreaker cb, RuntimeException toThrow) {
        try {
            cb.executeSupplier(() -> { throw toThrow; });
        } catch (RuntimeException ignored) {
            // expected — the call failed; we only care about the breaker's bookkeeping
        }
    }

    @Test
    void predicateRecordsRetryableAndInfraFaultsButNotNonRetryable() {
        assertThat(BreakerRecordingConfig.isRetryableFault(
                new RateLimitException("openai", "gpt-4o-mini", null))).isTrue();
        assertThat(BreakerRecordingConfig.isRetryableFault(
                new ContextWindowExceededException("openai", "gpt-4o-mini", null))).isFalse();
        assertThat(BreakerRecordingConfig.isRetryableFault(new IOException("socket"))).isTrue();
    }

    @Test
    void nonRetryableFaultsDoNotOpenTheBreaker() {
        CircuitBreaker cb = CircuitBreaker.of("non-retryable", config());
        for (int i = 0; i < 4; i++) {
            fail(cb, new ContextWindowExceededException("openai", "gpt-4o-mini", null));
        }
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);   // user-fault errors never cool down
    }

    @Test
    void retryableFaultsOpenTheBreaker() {
        CircuitBreaker cb = CircuitBreaker.of("retryable", config());
        for (int i = 0; i < 4; i++) {
            fail(cb, new RateLimitException("openai", "gpt-4o-mini", null));
        }
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.OPEN);     // real deployment faults do
    }
}
