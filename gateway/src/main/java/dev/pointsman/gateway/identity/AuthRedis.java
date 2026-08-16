package dev.pointsman.gateway.identity;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * The identity cache's L2 operations on the <b>cache</b> Redis instance: get/set the bundle + negative
 * markers, and publish invalidation messages. Wraps a private, blocking-sync {@link StringRedisTemplate}
 * over the cache connection factory (the D-redis posture — a virtual thread parks cheaply on the await);
 * deliberately not exposed as a {@code StringRedisTemplate} bean, so it never collides with the legacy
 * {@code CooldownCache}'s {@code Optional<StringRedisTemplate>}.
 *
 * <p><b>Fail-open.</b> Every method swallows Redis errors (logs at debug) and behaves as a miss / no-op,
 * so a Redis outage degrades the auth path to L1 + Postgres rather than failing requests. (Budget
 * fail-<em>closed</em> is a separate concern enforced in the rate limiter, not here.)
 *
 * <p>Present only when {@code pointsman.redis.enabled=true}; the resolver injects it as {@code Optional} and
 * runs L1 + Postgres when it is absent.
 */
@Component
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class AuthRedis {

    private static final Logger log = LoggerFactory.getLogger(AuthRedis.class);

    private final StringRedisTemplate redis;

    public AuthRedis(@Qualifier("cacheConnectionFactory") LettuceConnectionFactory cacheConnectionFactory) {
        StringRedisTemplate template = new StringRedisTemplate(cacheConnectionFactory);
        template.afterPropertiesSet();
        this.redis = template;
    }

    /** Value at {@code key}, or empty on miss or any Redis error (fail-open). */
    public Optional<String> get(String key) {
        try {
            return Optional.ofNullable(redis.opsForValue().get(key));
        } catch (RuntimeException e) {
            log.debug("AuthRedis get failed for {} ({}) — treating as miss", key, e.toString());
            return Optional.empty();
        }
    }

    /** Best-effort set with TTL; a failure is a no-op (the entry is simply not L2-cached). */
    public void setEx(String key, String value, Duration ttl) {
        try {
            redis.opsForValue().set(key, value, ttl);
        } catch (RuntimeException e) {
            log.debug("AuthRedis setEx failed for {} ({}) — skipping L2 write", key, e.toString());
        }
    }

    /** Best-effort delete of one or more keys (used by invalidation). */
    public void del(String... keys) {
        try {
            redis.delete(List.of(keys));
        } catch (RuntimeException e) {
            log.debug("AuthRedis del failed ({}) — relying on TTL", e.toString());
        }
    }

    /** Best-effort publish to a channel (the invalidation fan-out). */
    public void publish(String channel, String message) {
        try {
            redis.convertAndSend(channel, message);
        } catch (RuntimeException e) {
            log.debug("AuthRedis publish failed on {} ({}) — relying on TTL backstop", channel, e.toString());
        }
    }

    /**
     * Best-effort <b>pipelined</b> publish of many messages on one channel — the parent-mutation fan-out.
     * One round trip per batch instead of one per message, so a several-thousand-key parent costs
     * milliseconds of admin-path Redis work, not seconds of sequential round trips.
     */
    public void publishAll(String channel, List<String> messages) {
        try {
            byte[] ch = channel.getBytes(StandardCharsets.UTF_8);
            redis.executePipelined((RedisCallback<Object>) connection -> {
                for (String message : messages) {
                    connection.commands().publish(ch, message.getBytes(StandardCharsets.UTF_8));
                }
                return null;
            });
        } catch (RuntimeException e) {
            log.debug("AuthRedis publishAll failed on {} ({}) — relying on TTL backstop", channel, e.toString());
        }
    }
}
