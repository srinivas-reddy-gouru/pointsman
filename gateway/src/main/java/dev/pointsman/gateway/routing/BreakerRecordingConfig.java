package dev.pointsman.gateway.routing;

import io.github.resilience4j.common.circuitbreaker.configuration.CircuitBreakerConfigCustomizer;
import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.exception.RateLimitException;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Makes the per-provider circuit breakers cool a deployment down for <b>retryable faults only</b>.
 *
 * <p>By default a breaker counts every exception toward its failure rate. That's wrong for an LLM
 * gateway: a {@code context-length-exceeded}, content-policy, or auth error is the <em>request's</em>
 * fault, not the deployment's — counting it could open the breaker and pull a perfectly healthy model
 * out of rotation for everyone (the LiteLLM
 * <a href="https://github.com/BerriAI/litellm/issues/5225">#5225</a> footgun the routing design calls out).
 *
 * <p>So each breaker is customised to record a failure only when the fault is retryable, reusing
 * {@link GatewayException#isRetryable()} as the single source of truth (no duplicated exception lists in
 * YAML). Non-retryable faults still propagate to the router — they just don't count toward opening the
 * breaker. Infrastructure faults (I/O, timeout, anything non-{@code GatewayException}) are treated as
 * retryable and do count. Two retryable-looking conditions are excluded on purpose because they
 * resolve on their own and the cooldown clock already handles them: billing exhaustion (by its own
 * {@code isRetryable()}) and a rate limit (by name, in {@link #isRetryableFault}) - see the comment
 * there for why they are one rule.
 *
 * <p>One customiser per provider breaker instance (the names match {@code LlmProvider.name()} and the
 * {@code resilience4j.circuitbreaker.instances.*} in {@code application.yml}); add a line when a new
 * provider is introduced.
 */
@Configuration
public class BreakerRecordingConfig {

    @Bean
    CircuitBreakerConfigCustomizer openaiBreakerRecording() {
        return recordRetryableOnly("openai");
    }

    @Bean
    CircuitBreakerConfigCustomizer anthropicBreakerRecording() {
        return recordRetryableOnly("anthropic");
    }

    @Bean
    CircuitBreakerConfigCustomizer ollamaBreakerRecording() {
        return recordRetryableOnly("ollama");
    }

    private static CircuitBreakerConfigCustomizer recordRetryableOnly(String instance) {
        return CircuitBreakerConfigCustomizer.of(instance,
                builder -> builder.recordException(BreakerRecordingConfig::isRetryableFault));
    }

    /**
     * Whether a fault should count toward opening the breaker: a {@link GatewayException} only when it is
     * retryable; any other throwable (I/O, timeout, unexpected) is treated as a real, retryable fault.
     */
    static boolean isRetryableFault(Throwable t) {
        // A RATE LIMIT NEVER OPENS THE BREAKER. This follows the billing-exhaustion precedent
        // (ProviderBillingException.isRetryable()=false, routed out of this predicate during the
        // billing slice) for the same reason: an open circuit would keep the provider excluded
        // AFTER the condition had cleared, where the cooldown's clock heals the moment it does.
        // The two decisions are ONE rule - a condition that resolves on its own, and that the
        // cooldown already handles, is not the provider's health. The difference in mechanism:
        // billing is excluded by its own isRetryable() because nothing should retry it; a rate
        // limit stays retryable (the ladder advances past it, another key or provider may serve)
        // and is excluded here by name instead. Since credential pools the breaker is also the
        // wrong GRAIN: it is per provider, and a 429 is a fact about one key, so recording it let
        // one always-limited key open the provider on its fifth recorded call while a healthy
        // sibling sat idle - observed live, and pinned as
        // ProviderCredentialCooldownTest.M_A_429_ON_ONE_CREDENTIAL_MUST_NOT_EXCLUDE_A_SIBLING.
        // A provider that rate-limits every request for an hour is, from the caller's side,
        // down - and it is handled: each 429 cools the key that saw it for the provider's own
        // Retry-After (or the configured default), so the probe rate is the vendor's ask, not a
        // hammer. The breaker keeps 5xx, timeouts and connection faults, which is what it is for.
        if (t instanceof RateLimitException) {
            return false;
        }
        // Campaign 73: an attempt refused because the registry changed under the request was never sent - it says
        // nothing about the provider's health, so it never counts towards opening the breaker.
        if (AttemptBinding.isConfigurationChanged(t)) {
            return false;
        }
        return !(t instanceof GatewayException ge) || ge.isRetryable();
    }

    /**
     * The SAME recording rule for DYNAMICALLY created breakers (row-backed providers). The
     * per-instance customizers above cover only the three code-backed names; a breaker created
     * at first traffic for a registry row inherited {@code configs.default} WITHOUT the
     * predicate - so a caller-shaped 400, or an exhausted provider account (isRetryable=false
     * by design: an open circuit would keep excluding the provider AFTER the top-up), counted
     * toward opening it. {@code ModelRouter} passes this config at both breaker-creation
     * sites; for the three eagerly-created yml instances the registry returns the existing
     * breaker and this config is ignored, so their customized behaviour is untouched.
     */
    public static io.github.resilience4j.circuitbreaker.CircuitBreakerConfig retryableOnly(
            io.github.resilience4j.circuitbreaker.CircuitBreakerConfig base) {
        return io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.from(base)
                .recordException(BreakerRecordingConfig::isRetryableFault)
                .build();
    }
}
