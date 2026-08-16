package dev.pointsman.gateway.redis;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Runs Lua scripts atomically on the <b>counter</b> Redis. Every rate-limit strategy executes its
 * read-decide-write as a single Lua script through here, so two concurrent requests can never both pass
 * on a stale read — atomicity is guaranteed by Redis's single-threaded script execution.
 *
 * <p>Uses {@link StringRedisTemplate#execute} which loads each script once and runs it via {@code EVALSHA},
 * falling back to {@code EVAL} on {@code NOSCRIPT} (e.g. after a Redis restart) automatically. The template
 * is blocking-sync over Lettuce — a virtual thread parks cheaply on the await (the D-redis posture); the
 * template is built privately here rather than exposed as a bean, so it never collides with the legacy
 * {@code CooldownCache}'s {@code Optional<StringRedisTemplate>}.
 *
 * <p>Only present when {@code pointsman.redis.enabled=true} (the H2 fast suite runs without it).
 */
@Component
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class RedisScriptExecutor {

    private final StringRedisTemplate redis;

    public RedisScriptExecutor(
            @Qualifier("counterConnectionFactory") LettuceConnectionFactory counterConnectionFactory) {
        StringRedisTemplate template = new StringRedisTemplate(counterConnectionFactory);
        template.afterPropertiesSet();
        this.redis = template;
    }

    /**
     * Executes {@code script} atomically and returns its {@code Long} result.
     *
     * @param script the Lua script (its SHA is cached; EVALSHA with EVAL fallback)
     * @param keys   the KEYS[] the script touches (must be a single hash-slot in Cluster — strategies
     *               use single-key scripts or hash-tag accordingly)
     * @param args   the ARGV[] passed to the script
     */
    public Long evalLong(RedisScript<Long> script, List<String> keys, String... args) {
        return redis.execute(script, keys, (Object[]) args);
    }

    /**
     * Loads a Lua script from the classpath as a {@code Long}-returning {@link RedisScript}. The SHA is
     * computed once and reused via {@code EVALSHA} (with {@code EVAL} fallback on {@code NOSCRIPT}).
     */
    public RedisScript<Long> longScript(String classpathLocation) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(classpathLocation));
        script.setResultType(Long.class);
        return script;
    }

    /**
     * Executes {@code script} atomically and returns its Lua-table result as a list of longs -
     * for the one script that answers with more than a verdict (the atomic reserve returns its
     * per-metric remaining values alongside which counter ran out).
     */
    @SuppressWarnings("unchecked")
    public java.util.List<Long> evalLongs(RedisScript<java.util.List> script, List<String> keys,
                                          String... args) {
        return (java.util.List<Long>) redis.execute(script, keys, (Object[]) args);
    }

    /** Loads a Lua script from the classpath as a list-returning {@link RedisScript}. */
    @SuppressWarnings("rawtypes")
    public RedisScript<java.util.List> listScript(String classpathLocation) {
        DefaultRedisScript<java.util.List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(classpathLocation));
        script.setResultType(java.util.List.class);
        return script;
    }
}
