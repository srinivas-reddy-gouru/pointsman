package dev.pointsman.gateway.config;

import dev.pointsman.gateway.routing.HealthFilter;
import dev.pointsman.gateway.routing.CooldownCache;
import dev.pointsman.gateway.routing.RouteContext;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * THE WEDGED-BREAKER FIX, pinned at its root: row-backed providers get DYNAMICALLY created
 * breaker instances (only openai/anthropic/ollama are named in application.yml), and the library
 * default they used to inherit does not transition OPEN to HALF_OPEN on its own - the transition
 * happens on the first permitted call, which HealthFilter prevents by excluding OPEN providers
 * while a healthy sibling serves. Observed live: kimi's breaker OPEN for 9+ hours with zero
 * failures in the preceding 90 minutes, every request silently served by the fallback tail. For
 * a bandit run that is worse than an outage: the arm is INVISIBLE to the sampler - no sample, no
 * reward, posterior frozen at prior - and on the belief surface it reads as under-exploration.
 *
 * <p>The fix is a {@code resilience4j.circuitbreaker.configs.default} block: dynamic instances
 * inherit the same tuned values as the named ones PLUS automatic-transition-from-open-to-half-open,
 * so an open breaker re-admits its probe by timer instead of waiting for a call the filter will
 * never send. HALF_OPEN already passes the filter ("so recovery can be tried").
 */
@SpringBootTest
@ActiveProfiles("test")
class BreakerDefaultConfigTest {

    @Autowired CircuitBreakerRegistry registry;

    @Test
    @DisplayName("a dynamic (row-backed) breaker inherits the tuned default: automatic half-open, 10s wait, 5-call window")
    void dynamicBreakerInheritsTheTunedDefault() {
        // Exactly what DynamicProviderFactory/ModelRouter do for a row-backed vendor: create by name.
        CircuitBreakerConfig config = registry.circuitBreaker("some-row-backed-vendor").getCircuitBreakerConfig();

        assertThat(config.isAutomaticTransitionFromOpenToHalfOpenEnabled())
                .as("without this, an OPEN breaker on a provider with a healthy sibling never "
                        + "receives the call that would half-open it - permanent exclusion, and an "
                        + "arm the bandit cannot see")
                .isTrue();
        assertThat(config.getWaitIntervalFunctionInOpenState().apply(1))
                .as("the named instances' 10s, not the library default's 60s")
                .isEqualTo(Duration.ofSeconds(10).toMillis());
        assertThat(config.getMinimumNumberOfCalls())
                .as("the named instances' 5, not the library default's 100 - a row-backed vendor "
                        + "should trip and recover on the same scale as the code-backed ones")
                .isEqualTo(5);
    }

    @Test
    @DisplayName("the mechanism end-to-end: an open breaker self-heals past the health filter by timer alone")
    void openBreakerReentersTheFilterWithNoCallEverMade() {
        // A registry shaped like the fix's default, with a test-scale wait so the timer fires in
        // milliseconds. No call is EVER made through this breaker - the wedge scenario exactly.
        CircuitBreakerRegistry fast = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .waitDurationInOpenState(Duration.ofMillis(200))
                .build());
        HealthFilter filter = new HealthFilter(fast, new CooldownCache(Optional.empty(), 5),
                dev.pointsman.gateway.routing.ProviderCredentialPool.deploymentOnly());
        RouteCandidate pinned = RouteCandidate.of("wedged", "wedged-model");
        RouteCandidate sibling = RouteCandidate.of("healthy", "other-model");
        RouteContext ctx = new RouteContext(null, "wedged-model");

        fast.circuitBreaker("wedged").transitionToOpenState();
        assertThat(filter.apply(List.of(pinned, sibling), ctx))
                .as("while OPEN the filter excludes it - this is the exclusion that used to be permanent")
                .containsExactly(sibling);

        Awaitility.await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(filter.apply(List.of(pinned, sibling), ctx))
                        .as("the timer half-opens it with no call ever made; HALF_OPEN passes the "
                                + "filter so the probe traffic can flow")
                        .containsExactly(pinned, sibling));
    }
}
