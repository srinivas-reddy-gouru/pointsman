package dev.pointsman.gateway.routing;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;

/**
 * THE ONE WAY to fetch a provider's circuit breaker, so that whoever looks first creates it
 * with the recording rule.
 *
 * <p>A registry lookup by name creates the breaker with the registry default when none exists,
 * and the default is {@code configs.default} WITHOUT {@link BreakerRecordingConfig}'s predicate
 * (a yaml config cannot carry a Java predicate; the three yaml-named vendors get theirs through
 * per-instance customizers). Three readers look a provider's breaker up on every request - the
 * health filter before the strategy, the ladder at every rung, and the router around the call -
 * and for a row-backed provider the filter looks FIRST. So the router's careful
 * creation-with-predicate found a breaker the filter had already created without one, and the
 * predicate never attached: the fourth instance of the configs.default shape, found live the day
 * after the recording fix shipped, when a pool of one that always answered 429 opened its
 * breaker on the fifth recorded call exactly as before the fix.
 *
 * <p>The fix is not "make the filter careful too" - that is how there was a fourth - but one
 * derivation every reader shares, guarded by {@code ResilienceDefaultsGuardTest}, which refuses a
 * by-name lookup anywhere else in production code.
 */
public final class ProviderBreakers {

    private ProviderBreakers() {
    }

    /** The provider's breaker, created with the recording rule if this is the first look. */
    public static CircuitBreaker forProvider(CircuitBreakerRegistry registry, String providerName) {
        return registry.circuitBreaker(providerName,
                () -> BreakerRecordingConfig.retryableOnly(registry.getDefaultConfig()));
    }
}
