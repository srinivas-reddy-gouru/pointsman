package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.identity.AuthRedis;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * The publisher half of cross-instance cache invalidation (multi-instance slice B, finding M-3):
 * {@code DELETE /internal/cache} reaches ONE instance, which clears its own L1 and the shared L2; this
 * tells the other N-1 to drop their L1 too, on {@value #CHANNEL}, the identity invalidation's shape.
 *
 * <p>Its own channel, not M-1's {@code control.changed}. M-1 ruled one channel for four snapshots
 * because every control write means the same thing to a subscriber: re-read state, converge on a
 * version, and a reconciler can catch a missed message by comparing versions. An invalidation is not
 * that. It is an instruction to drop entries, there is no version of "the cache" to converge on, a
 * missed message has only the L1 TTL as its backstop, and riding {@code control.changed} would make
 * every cache flush re-read four control tables on every instance while making a flush and a
 * control write indistinguishable on the wire. Same transport, different kind, own channel.
 *
 * <p>Best-effort, like every publish on {@link AuthRedis}: a failed publish is counted and the
 * publishing instance's local effect stands; the other instances' L1 TTL is the backstop.
 */
@Component
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class CacheInvalidationPublisher {

    public static final String CHANNEL = "illg:cache:invalidate";
    private static final Logger log = LoggerFactory.getLogger(CacheInvalidationPublisher.class);

    private final AuthRedis redis;
    private final Counter published;

    public CacheInvalidationPublisher(AuthRedis redis, MeterRegistry meters) {
        this.redis = redis;
        this.published = Counter.builder("gateway.cache.invalidation.published")
                .description("cache invalidations published to the other instances (M-3)")
                .register(meters);
    }

    /** Publish after the shared L2 is already flushed - same order as the identity fan-out. */
    public void publish(CacheInvalidationMessage message) {
        if (message.refused()) {
            throw new IllegalArgumentException("refused messages are never published: " + message.reason());
        }
        redis.publish(CHANNEL, message.wire());
        published.increment();
        log.info("cache invalidation published: {}", message.wire());
    }
}
