package dev.pointsman.gateway.routing;

import io.github.resilience4j.common.circuitbreaker.configuration.CircuitBreakerConfigCustomizer;
import dev.pointsman.gateway.exception.GatewayException;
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
 * retryable and do count.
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
