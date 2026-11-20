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
                new dev.pointsman.gateway.exception.BadGatewayException("openai", "gpt-4o-mini", null))).isTrue();
        assertThat(BreakerRecordingConfig.isRetryableFault(
                new ContextWindowExceededException("openai", "gpt-4o-mini", null))).isFalse();
        assertThat(BreakerRecordingConfig.isRetryableFault(new IOException("socket"))).isTrue();
    }

    /**
     * A rate limit follows the billing precedent below, and for the same reason: it resolves on
     * its own and the cooldown clock already handles it, so an open circuit would only keep the
     * provider excluded after the limit had cleared. Since credential pools the breaker is also the
     * wrong grain - per provider, where a 429 is a fact about one key. It stays RETRYABLE (the
     * ladder advances past it); it is excluded from the recording predicate by name.
     */
    @Test
    void rateLimitsFollowTheBillingPrecedent() {
        assertThat(new RateLimitException("openai", "gpt-4o-mini", null).isRetryable()).isTrue();
        assertThat(BreakerRecordingConfig.isRetryableFault(
                new RateLimitException("openai", "gpt-4o-mini", null))).isFalse();
        CircuitBreaker cb = CircuitBreaker.of("limited", config());
        for (int i = 0; i < 4; i++) {
            fail(cb, new RateLimitException("openai", "gpt-4o-mini", null));
        }
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void billingExhaustionNeverOpensTheBreaker() {
        // The ordered posture: cooldown-style, not breaker-feeding. An empty provider account is
        // the operator's condition; an OPEN circuit would keep the provider excluded AFTER the
        // top-up, where the cooldown's probe clock heals immediately. isRetryable()=false routes
        // it out of the recording predicate.
        assertThat(BreakerRecordingConfig.isRetryableFault(
                new dev.pointsman.gateway.exception.ProviderBillingException(
                        "deepseek", "deepseek-chat", null))).isFalse();
        CircuitBreaker cb = CircuitBreaker.of("billing", config());
        for (int i = 0; i < 4; i++) {
            fail(cb, new dev.pointsman.gateway.exception.ProviderBillingException(
                    "deepseek", "deepseek-chat", null));
        }
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void dynamicBreakersInheritTheRecordingRule() {
        // The row-backed gap: dynamically created breakers inherited configs.default WITHOUT the
        // predicate, so caller errors and billing exhaustion counted toward opening deepseek's
        // breaker while the three yml-named vendors were protected. retryableOnly() is what
        // ModelRouter.breakerFor now passes at creation.
        CircuitBreakerConfig derived = BreakerRecordingConfig.retryableOnly(
                CircuitBreakerConfig.custom()
                        .slidingWindowSize(4).minimumNumberOfCalls(4).failureRateThreshold(50f)
                        .build());
        CircuitBreaker cb = CircuitBreaker.of("row-backed", derived);
        for (int i = 0; i < 4; i++) {
            fail(cb, new dev.pointsman.gateway.exception.ProviderBillingException(
                    "deepseek", "deepseek-chat", null));
        }
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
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
        // A 5xx is the deployment's own fault - the fixture used to be a 429, which is now
        // excluded by name (rateLimitsFollowTheBillingPrecedent); the property under test here
        // is that a GENUINE fault still opens the breaker, so the fixture is one.
        CircuitBreaker cb = CircuitBreaker.of("retryable", config());
        for (int i = 0; i < 4; i++) {
            fail(cb, new dev.pointsman.gateway.exception.BadGatewayException("openai", "gpt-4o-mini", null));
        }
        assertThat(cb.getState()).isEqualTo(CircuitBreaker.State.OPEN);     // real deployment faults do
    }
}
