package dev.pointsman.gateway.cache;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;

/**
 * The subscriber half of cross-instance cache invalidation (M-3): every instance drops its own L1
 * when any instance's admin door flushes. NOT auto-started - {@code RedisSubscriptionSupervisor}
 * owns starting every container bean in the background with retries (the M-1 listener's shape).
 *
 * <p>The listener drops L1 ONLY. The publishing instance already flushed the shared L2 before it
 * published; if every subscriber flushed L2 again, one admin call would become N prefix scans.
 *
 * <p>Refusal semantics fan out unchanged: the door refuses a glob in the tenant parameter (8.19), and
 * a message whose tenant carries a glob is refused here too - counted on
 * {@code gateway.cache.invalidation.refused}, logged, never applied. The all-marker is a legitimate
 * operation and is applied; the two stay distinguishable because the wire spells them differently
 * ({@link CacheInvalidationMessage}).
 */
@Configuration
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class CacheInvalidationListener {

    private static final Logger log = LoggerFactory.getLogger(CacheInvalidationListener.class);

    /** What a received invalidation does on this instance: drop the in-process tier. */
    @FunctionalInterface
    public interface LocalEvictor {
        void evictLocal(CacheInvalidationMessage message);
    }

    @Bean
    RedisMessageListenerContainer cacheInvalidationContainer(
            @Qualifier("cacheConnectionFactory") LettuceConnectionFactory cacheConnectionFactory,
            CacheService cacheService, MeterRegistry meters) {
        return container(cacheConnectionFactory, cacheService::evictLocal, meters);
    }

    /**
     * The container as production builds it, exposed so a test can run a second instance's listener
     * over its own L1 against the same Redis. Not auto-started; the caller (the supervisor in
     * production, the test otherwise) starts it.
     */
    public static RedisMessageListenerContainer container(LettuceConnectionFactory factory,
                                                          LocalEvictor evictor, MeterRegistry meters) {
        Counter refused = Counter.builder("gateway.cache.invalidation.refused")
                .description("cache invalidation messages dropped for carrying a glob or an unknown form (M-3)")
                .register(meters);
        RedisMessageListenerContainer container = new RedisMessageListenerContainer() {
            @Override
            public boolean isAutoStartup() {
                return false;
            }
        };
        container.setConnectionFactory(factory);
        container.addMessageListener(
                (message, pattern) -> {
                    String raw = new String(message.getBody(), StandardCharsets.UTF_8);
                    CacheInvalidationMessage parsed = CacheInvalidationMessage.parse(raw);
                    if (parsed.refused()) {
                        refused.increment();
                        log.warn("cache invalidation message refused, not applied: {}", parsed.reason());
                        return;
                    }
                    Counter.builder("gateway.cache.invalidation.received")
                            .tag("scope", parsed.kind().name().toLowerCase(java.util.Locale.ROOT))
                            .description("cache invalidations received from another instance and applied to L1 (M-3)")
                            .register(meters)
                            .increment();
                    evictor.evictLocal(parsed);
                },
                new ChannelTopic(CacheInvalidationPublisher.CHANNEL));
        return container;
    }
}
