package dev.pointsman.gateway.control;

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
 * The {@code control.changed} subscription (M-1), the registry listener's shape: a
 * {@link RedisMessageListenerContainer} that is NOT auto-started, because
 * {@code RedisSubscriptionSupervisor} owns starting every container in the background with retries
 * and re-checks each one every thirty seconds - a Redis that is slow at boot is a staleness problem,
 * not a reason to refuse to serve. The bean joins the supervisor by being a container bean; it
 * invents no lifecycle of its own.
 */
@Configuration
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class ControlChangedListener {

    private static final Logger log = LoggerFactory.getLogger(ControlChangedListener.class);

    @Bean
    RedisMessageListenerContainer controlChangedContainer(
            @Qualifier("cacheConnectionFactory") LettuceConnectionFactory cacheConnectionFactory,
            ControlPlaneSnapshots snapshots) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer() {
            @Override
            public boolean isAutoStartup() {
                return false;
            }
        };
        container.setConnectionFactory(cacheConnectionFactory);
        container.addMessageListener(
                (message, pattern) -> {
                    String version = new String(message.getBody(), StandardCharsets.UTF_8);
                    log.debug("control.changed received (version {}) - reloading the four snapshots", version);
                    long v;
                    try {
                        v = Long.parseLong(version.trim());
                    } catch (NumberFormatException malformed) {
                        v = snapshots.version();   // reload anyway; the reconciler settles the number
                    }
                    snapshots.reloadAll(v);
                },
                new ChannelTopic(ControlChangePublisher.CHANNEL));
        return container;
    }
}
