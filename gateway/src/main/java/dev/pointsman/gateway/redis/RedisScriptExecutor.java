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

    private final RedisBreaker breaker;

    /** Test convenience: its own breaker, so a test that is about scripts is not about circuits. */
    public RedisScriptExecutor(
            @Qualifier("counterConnectionFactory") LettuceConnectionFactory counterConnectionFactory) {
        this(counterConnectionFactory, new RedisBreaker());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RedisScriptExecutor(
            @Qualifier("counterConnectionFactory") LettuceConnectionFactory counterConnectionFactory,
            RedisBreaker breaker) {
        // THE COUNTER ENDPOINT CLUSTERS. It did not, and the refusal that stood here is the
        // thing this arc replaced, so what follows is why it is gone rather than why it was right.
        //
        // limit_rule_reserve.lua still reserves every counter a request touches in ONE script,
        // and that is still not a performance choice: it is check-then-apply, so the decision is
        // made against state that cannot move between the check and the apply. It is why a request
        // never half-spends a budget it was about to be refused for. Nothing about that changed.
        //
        // What changed is the tag. The refusal read the choice as "tag by the request's scope"
        // (co-locates, but fragments any shared counter) versus "tag by each counter's own scope"
        // (keeps them whole, but the call spans slots) and found both fatal. Both readings are
        // true. Neither is the question, which is whether the COUNTER is shared across tenants -
        // and ScopePath makes that a comparison against three constants, because it refuses any
        // path with more than one TENANT or a TENANT anywhere but directly below the root.
        //
        // So counters that are not shared take the tenant's tag and co-locate, the supra-tenant
        // ones take a fixed {platform} tag and reserve in a second call, and a request's keys span
        // at most two slots by construction rather than however many scopes it walked. See
        // CounterSlot for the tag and LimitRuleEngine#reserveOnce for the two calls.
        StringRedisTemplate template = new StringRedisTemplate(counterConnectionFactory);
        template.afterPropertiesSet();
        this.redis = template;
        this.breaker = breaker;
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
        return breaker.call("evalLong", () -> redis.execute(script, keys, (Object[]) args));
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

    /** Slice S4a: the apply script answers with a STATUS WORD the caller records durably. */
    public String evalString(RedisScript<String> script, List<String> keys, String... args) {
        return breaker.call("evalString", () -> redis.execute(script, keys, (Object[]) args));
    }

    public RedisScript<String> stringScript(String classpathLocation) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(classpathLocation));
        script.setResultType(String.class);
        return script;
    }

    /** Whether the counter endpoint is a Redis Cluster (slice S4a refuses to activate against one). */
    public boolean clusterMode() {
        return redis.getConnectionFactory() instanceof LettuceConnectionFactory lettuce && lettuce.isClusterAware();
    }

    /**
     * Executes {@code script} atomically and returns its Lua-table result as a list of longs -
     * for the one script that answers with more than a verdict (the atomic reserve returns its
     * per-metric remaining values alongside which counter ran out).
     */
    @SuppressWarnings("unchecked")
    public java.util.List<Long> evalLongs(RedisScript<java.util.List> script, List<String> keys,
                                          String... args) {
        // The breaker throws when open, which lands in LimitRuleEngine.attempt's catch - the same
        // branch a timeout or a refused connection takes, so budgets still fall back to the ledger
        // and rates still fail open. That asymmetry is preserved by construction here rather than
        // re-implemented.
        return (java.util.List<Long>) breaker.call("evalLongs",
                () -> redis.execute(script, keys, (Object[]) args));
    }

    /**
     * The STRING keys matching {@code pattern}, by SCAN (never KEYS). Cold path only: the one-time budget fence
     * installation adopts the cost counters that existed before the fence. Standalone topology only.
     */
    public List<String> scanStringKeys(String pattern) {
        List<String> found = new java.util.ArrayList<>();
        try (var cursor = redis.scan(org.springframework.data.redis.core.ScanOptions.scanOptions()
                .match(pattern).count(1000).type(org.springframework.data.redis.connection.DataType.STRING).build())) {
            cursor.forEachRemaining(found::add);
        }
        return found;
    }

    /** The counter server's {@code run_id} (INFO server), for the installation's record. */
    public String serverRunId() {
        return redis.execute((org.springframework.data.redis.core.RedisCallback<String>) connection -> {
            java.util.Properties info = connection.serverCommands().info("server");
            return info == null ? null : info.getProperty("run_id");
        });
    }

    /** Whether {@code key} exists: the recovery boundary's counter-store loss check reads epoch hashes this way. */
    public boolean hasKey(String key) {
        return Boolean.TRUE.equals(redis.hasKey(key));
    }

    /** The members of a set: the budget evidence report (Step 3, B3) reads a tag's fence counter registry this way. */
    public java.util.Set<String> members(String key) {
        java.util.Set<String> m = redis.opsForSet().members(key);
        return m == null ? java.util.Set.of() : m;
    }

    /** A plain GET, for the installation's evidence rows. */
    public String get(String key) {
        return redis.opsForValue().get(key);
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
