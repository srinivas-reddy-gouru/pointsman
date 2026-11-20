package dev.pointsman.gateway.registry;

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
 * The subscriber half of registry propagation (the {@code IdentityInvalidationListener} pattern on
 * its own channel): every instance reacts to {@value RegistryChangePublisher#CHANNEL} with one
 * {@code ModelRegistry.reload()} — a fresh snapshot within pub/sub latency, no restart, no TTL.
 * Reload is fail-static, so a poisoned publish can never take the data plane down. Present only when
 * Redis is enabled; the H2 fast suite runs the yaml seed path with no pub/sub at all.
 */
@Configuration
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class RegistryChangedListener {

    private static final Logger log = LoggerFactory.getLogger(RegistryChangedListener.class);

    @Bean
    RedisMessageListenerContainer registryChangedContainer(
            @Qualifier("cacheConnectionFactory") LettuceConnectionFactory cacheConnectionFactory,
            ModelRegistry registry) {

        RedisMessageListenerContainer container = new RedisMessageListenerContainer() {
            /** RedisMessageListenerContainer exposes no setAutoStartup, so the SmartLifecycle
             *  default is overridden here. */
            @Override
            public boolean isAutoStartup() {
                return false;
            }
        };
        container.setConnectionFactory(cacheConnectionFactory);
        // NOT auto-started: RedisSubscriptionSupervisor owns starting this, in the background and
        // with retries. Auto-start throws out of the Spring lifecycle when Redis is unreachable,
        // which fails the whole context - so a Redis that was slow or restarting at boot stopped
        // the gateway from coming up at all. A missing registry change channel is a
        // staleness problem, not a reason to refuse to serve.
        container.addMessageListener(
                (message, pattern) -> {
                    String version = new String(message.getBody(), StandardCharsets.UTF_8);
                    log.debug("registry.changed received (version {}) → reloading snapshot", version);
                    registry.reload();
                },
                new ChannelTopic(RegistryChangePublisher.CHANNEL));
        return container;
    }
}
