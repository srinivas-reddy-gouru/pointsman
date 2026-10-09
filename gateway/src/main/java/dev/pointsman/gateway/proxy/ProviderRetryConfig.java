package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.exception.ProviderErrorSummary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.retry.RetryCallback;
import org.springframework.retry.RetryContext;
import org.springframework.retry.RetryListener;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.retry.support.RetryTemplateBuilder;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.reactive.function.client.WebClientRequestException;

/**
 * The Spring AI {@link RetryTemplate} the code-backed chat models (OpenAI, Anthropic, Ollama) are
 * built with, replacing {@code SpringAiRetryAutoConfiguration#retryTemplate} (which backs off on
 * this bean) for ONE reason: its listener logged {@code throwable.getMessage()} AND the throwable,
 * and a Spring AI exception's message is {@code "HTTP <status> - <provider error body>"} - the body
 * that can echo the prompt or a credential (invariant 5; live probe, 9 October 2026).
 *
 * <p>The retry POLICY is the autoconfiguration's, unchanged and read from the same
 * {@code spring.ai.retry.*} properties ({@code max-attempts: 1} in application.yml: the gateway's
 * Resilience4j layer and fallback ladder own retry). Only the log line differs: the same WARN, the
 * same retry count, and the {@link ProviderErrorSummary} (exception class, closed category,
 * upstream status) instead of the message and stack.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(SpringAiRetryProperties.class)
public class ProviderRetryConfig {

    private static final Logger log = LoggerFactory.getLogger(ProviderRetryConfig.class);

    @Bean
    public RetryTemplate retryTemplate(SpringAiRetryProperties properties) {
        RetryTemplateBuilder builder = RetryTemplate.builder()
                .maxAttempts(properties.getMaxAttempts())
                .retryOn(TransientAiException.class)
                .retryOn(ResourceAccessException.class)
                .retryOn(WebClientRequestException.class)
                .exponentialBackoff(properties.getBackoff().getInitialInterval(),
                        properties.getBackoff().getMultiplier(), properties.getBackoff().getMaxInterval())
                .withListener(sanitizedListener());
        return builder.build();
    }

    /** The one retry log line: count + allowlisted summary, never the message or the throwable. */
    static RetryListener sanitizedListener() {
        return new RetryListener() {
            @Override
            public <T, E extends Throwable> void onError(RetryContext context, RetryCallback<T, E> callback,
                                                         Throwable throwable) {
                log.warn("Retry error. Retry count: {}, {}", context.getRetryCount(),
                        ProviderErrorSummary.of(throwable));
            }
        };
    }
}
