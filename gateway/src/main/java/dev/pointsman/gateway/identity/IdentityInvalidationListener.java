package dev.pointsman.gateway.identity;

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
 * The <b>subscriber</b> half of cross-instance cache invalidation. Every gateway instance runs this
 * listener on the cache Redis; when {@link IdentityInvalidator} publishes a key hash, this evicts that
 * hash from the local {@link IdentityResolver}'s L1 — so a revoke/limit-change on one instance takes
 * effect on all instances within pub/sub latency (milliseconds), not the cache TTL.
 *
 * <p>Subscribes on the same {@code cacheConnectionFactory} the bundles are stored on. Present only when
 * {@code pointsman.redis.enabled=true}.
 */
@Configuration
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class IdentityInvalidationListener {

    private static final Logger log = LoggerFactory.getLogger(IdentityInvalidationListener.class);

    @Bean
    RedisMessageListenerContainer identityInvalidationContainer(
            @Qualifier("cacheConnectionFactory") LettuceConnectionFactory cacheConnectionFactory,
            IdentityResolver resolver) {

        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(cacheConnectionFactory);
        container.addMessageListener(
                (message, pattern) -> {
                    String keyHash = new String(message.getBody(), StandardCharsets.UTF_8);
                    resolver.evictLocal(keyHash);
                    log.debug("Identity invalidation received → evicted L1 for {}", keyHash);
                },
                new ChannelTopic(IdentityCacheKeys.INVALIDATE_CHANNEL));
        return container;
    }
}
