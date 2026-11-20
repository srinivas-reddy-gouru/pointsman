package dev.pointsman.gateway.redis;

import io.lettuce.core.api.StatefulConnection;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettucePoolingClientConfiguration;

import java.time.Duration;

/**
 * Explicit, two-instance Lettuce Redis wiring. Spring Boot's Redis auto-configuration stays excluded;
 * this defines the two connection factories the gateway actually uses:
 * <ul>
 *   <li>{@code cacheConnectionFactory} — the auth two-tier cache's L2 (metadata).</li>
 *   <li>{@code counterConnectionFactory} — the rate-limit counters (and budgets) hot path.</li>
 * </ul>
 *
 * <h2>One Redis or two</h2>
 * Both factories are configured by explicit host/port (never a URL — there is a documented throughput
 * penalty to the URL form). They <b>default to the same {@code localhost:6379}</b>, so a single Redis
 * serves dev / test / single-node. Pointing the counter node at a second host (config only, no code
 * change) gives the F3 memory-isolation guarantee — a metadata-cache flood on the cache instance can
 * then never evict a live counter. (Logical DBs would NOT provide that: they share one maxmemory +
 * eviction policy.)
 *
 * <h2>Why Lettuce, and sync on the auth path</h2>
 * Lettuce is Netty/async and does not pin virtual threads (unlike Jedis's {@code synchronized} on JDK
 * &lt; 24). Per the D-redis decision the <em>auth</em> path uses blocking-sync calls over Lettuce (a
 * virtual thread parks cheaply on the blocking await); the counter pipeline may go async. Consumers
 * inject the factory they need by {@code @Qualifier} and build their own operations on top — so this
 * config defines no shared {@code RedisTemplate} bean (which would also collide with the legacy
 * {@code CooldownCache}'s {@code Optional<StringRedisTemplate>}).
 *
 * <h2>Test-suite guard</h2>
 * Guarded by {@code pointsman.redis.enabled}; the H2 fast suite sets it {@code false}, so 900+ unit/slice
 * tests need no Redis. The factories connect lazily, so even with it enabled the app boots without a
 * live Redis (failures surface only on first use, where each consumer fails open/closed per its rule).
 */
@Configuration
@EnableConfigurationProperties(RedisProperties.class)
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class RedisConfig {

    /** Periodic topology refresh interval for cluster mode. A backstop; the adaptive triggers on
     *  MOVED/ASK are what actually keep the slot map current. */
    private static final long TOPOLOGY_REFRESH_SECONDS = 60;

    private static final Logger log = LoggerFactory.getLogger(RedisConfig.class);

    /** Connection factory for the auth L2 metadata cache instance. */
    @Bean
    public LettuceConnectionFactory cacheConnectionFactory(RedisProperties props) {
        return factory("cache", props.cache(), props.pool());
    }

    /** Connection factory for the rate-limit counter instance (may be a second physical Redis — F3). */
    @Bean
    public LettuceConnectionFactory counterConnectionFactory(RedisProperties props) {
        return factory("counter", props.counter(), props.pool());
    }

    private LettuceConnectionFactory factory(String name, RedisProperties.Node node, RedisProperties.Pool pool) {

        GenericObjectPoolConfig<StatefulConnection<?, ?>> poolConfig = new GenericObjectPoolConfig<>();
        poolConfig.setMaxTotal(pool.maxActive());
        poolConfig.setMaxIdle(pool.maxIdle());
        poolConfig.setMinIdle(pool.minIdle());
        poolConfig.setMaxWait(Duration.ofMillis(pool.maxWaitMs()));

        // THE COMMAND BUDGET. Without this, Lettuce's default of 60 seconds applied to every
        // consumer on this path, and a Redis that accepted connections without answering held a
        // request for a minute. What partly masked it was an accident of pool arithmetic: with
        // maxActive=16 and maxWait=100ms, sixteen requests hung for the full minute and the rest
        // failed fast on pool exhaustion into the fail-open path. So the blast radius was bounded
        // by the pool rather than by any deliberate budget, and the sixteen unlucky requests still
        // waited a minute each.
        //
        // With a 250ms budget that arithmetic changes for the better: the pool now recycles about
        // sixty-four times a second under a hanging Redis instead of once a minute, so pool
        // exhaustion stops being the thing that saves us and the timeout becomes the actual
        // control. Slice 2's breaker is what stops every request paying 250ms; this bounds the one
        // call.
        LettucePoolingClientConfiguration.LettucePoolingClientConfigurationBuilder clientBuilder =
                LettucePoolingClientConfiguration.builder()
                        .poolConfig(poolConfig)
                        .commandTimeout(Duration.ofMillis(node.commandTimeoutMs()));
        if (node.isCluster()) {
            // TOPOLOGY REFRESH. The adaptive triggers are the ones that matter: a MOVED or an ASK
            // means the map this client is holding is already wrong, and refreshing on that is how
            // a failover is followed within one request rather than within a poll interval. The
            // periodic refresh is a backstop for a topology change that produces no redirect at all
            // - a silent replica promotion, say - and 60s is chosen to be cheap rather than quick,
            // because the adaptive path is what carries the load.
            io.lettuce.core.cluster.ClusterTopologyRefreshOptions topology =
                    io.lettuce.core.cluster.ClusterTopologyRefreshOptions.builder()
                            .enablePeriodicRefresh(Duration.ofSeconds(TOPOLOGY_REFRESH_SECONDS))
                            .enableAllAdaptiveRefreshTriggers()
                            .build();
            clientBuilder.clientOptions(io.lettuce.core.cluster.ClusterClientOptions.builder()
                    .topologyRefreshOptions(topology)
                    .build());
        }
        LettuceClientConfiguration clientConfig = clientBuilder.build();

        LettuceConnectionFactory connectionFactory;
        if (node.isCluster()) {
            org.springframework.data.redis.connection.RedisClusterConfiguration cluster =
                    new org.springframework.data.redis.connection.RedisClusterConfiguration(node.seeds());
            if (!node.password().isBlank()) {
                cluster.setPassword(node.password());
            }
            connectionFactory = new LettuceConnectionFactory(cluster, clientConfig);
        } else {
            RedisStandaloneConfiguration standalone =
                    new RedisStandaloneConfiguration(node.host(), node.port());
            if (!node.password().isBlank()) {
                standalone.setPassword(node.password());
            }
            connectionFactory = new LettuceConnectionFactory(standalone, clientConfig);
        }
        // The mode is announced, like every other shared-or-local mode in this codebase. Two
        // components ran in the wrong mode for weeks this month because nothing said which one they
        // were in; a client talking to a cluster as though it were a single node is the same class
        // of defect and would present as sporadic MOVED errors rather than as a misconfiguration.
        log.info("Redis '{}' factory -> {} mode, {} (pooled: maxActive={}, maxWait={}ms, "
                        + "commandTimeout={}ms{})",
                name, node.mode(),
                node.isCluster() ? node.seeds() : node.host() + ":" + node.port(),
                pool.maxActive(), pool.maxWaitMs(), node.commandTimeoutMs(),
                node.isCluster() ? ", topologyRefresh=" + TOPOLOGY_REFRESH_SECONDS + "s + adaptive" : "");
        return connectionFactory;
    }
}
