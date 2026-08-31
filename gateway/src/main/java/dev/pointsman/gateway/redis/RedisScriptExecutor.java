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

    /** Test convenience: its own breaker and a standalone counter node, so a test that is about
     *  scripts is about neither circuits nor cluster mode. */
    public RedisScriptExecutor(
            @Qualifier("counterConnectionFactory") LettuceConnectionFactory counterConnectionFactory) {
        this(counterConnectionFactory, new RedisBreaker(),
                new RedisProperties(true, RedisProperties.Node.defaults(),
                        RedisProperties.Node.defaults(), RedisProperties.Pool.defaults()));
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RedisScriptExecutor(
            @Qualifier("counterConnectionFactory") LettuceConnectionFactory counterConnectionFactory,
            RedisBreaker breaker,
            dev.pointsman.gateway.redis.RedisProperties redisProps) {
        // RATE LIMITING REQUIRES A SINGLE REDIS. Refused here rather than discovered in production.
        //
        // limit_rule_reserve.lua reserves every counter a request touches in ONE script, and that
        // is not a performance choice: it is check-then-apply, so the decision is made against
        // state that cannot move between the check and the apply. It is why a request never
        // half-spends a budget it was about to be refused for.
        //
        // Those keys cannot share a hash slot. LimitResolver walks the scope path root-first and
        // collects rules from EVERY scope on it, plus a platform ceiling that is deliberately the
        // same counter for every tenant. So no single tag works: tagging by the request's scope
        // co-locates the call but fragments the shared counters (a platform ceiling per tenant is
        // not a ceiling), and tagging by each counter's own scope keeps them whole but leaves the
        // call spanning slots. The two requirements are irreconcilable while rules span scopes,
        // and a scope path STRUCTURALLY cannot be one level - ScopePath refuses a path that does
        // not end at the platform root.
        //
        // Splitting into one reserve per scope does work, and was measured: 2.38x the latency and
        // 0.42x the throughput, because the cost is round trips rather than keys. That is +1.12ms
        // on a control plane whose whole overhead is 2.43ms - a 45 percent tax on every request of
        // every deployment, to buy cluster support most will never use. Rejected on that number.
        //
        // See docs/project/design/multi-instance-and-redis.md for the full finding, including why
        // a cluster-only code path and a conditional refusal were both rejected.
        if (redisProps.counter().isCluster()) {
            throw new IllegalStateException(
                    "pointsman.redis.counter.mode=cluster is not supported: rate limiting reserves "
                    + "every counter a request touches in one atomic script, and those keys cannot "
                    + "be made to share a hash slot because limit rules span scopes. Point the "
                    + "COUNTER endpoint at a single Redis. Cluster mode is supported everywhere "
                    + "else - the cache endpoint, identity, pub/sub, cooldowns and outbound "
                    + "tallies are all single-key and cluster-safe. Set "
                    + "pointsman.redis.counter.mode=standalone, or pointsman.redis.enabled=false "
                    + "to run without the counter store at all (limits then fail open).");
        }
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

    /** Loads a Lua script from the classpath as a list-returning {@link RedisScript}. */
    @SuppressWarnings("rawtypes")
    public RedisScript<java.util.List> listScript(String classpathLocation) {
        DefaultRedisScript<java.util.List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(classpathLocation));
        script.setResultType(java.util.List.class);
        return script;
    }
}
