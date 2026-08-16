package dev.pointsman.gateway.cache;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisConnectionException;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.codec.StringCodec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.util.StringUtils;

import java.time.Duration;

/**
 * The cache tier's ONE Lettuce connection, held lazily so the boot invariant survives the client
 * swap: Jedis connected lazily (a dead Redis at startup booted the gateway degraded), but Lettuce's
 * {@code connect()} is eager and throws. This holder attempts the connect on first use instead —
 * while Redis is down every call throws {@link RedisConnectionException}, which the cache's
 * fail-open catches turn into misses/no-ops, and the next call retries. Once connected, Lettuce's
 * own auto-reconnect owns recovery, and the connection is shared (thread-safe, multiplexed,
 * pipelined — no pool, no checkout, nothing to exhaust).
 *
 * <p>Every command carries the hard budget ({@code pointsman.cache.l2.op-timeout-ms}): a slow Redis
 * costs at most the budget, never a parked thread. On first successful connect the optional
 * {@code maxmemory}/{@code maxmemory-policy} eviction config is applied best-effort.
 */
public class CacheRedisConnection implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(CacheRedisConnection.class);

    private final RedisClient client;
    private final Duration opTimeout;
    private final String maxMemory;
    private final String maxMemoryPolicy;

    private volatile StatefulRedisConnection<String, byte[]> connection;

    public CacheRedisConnection(RedisClient client, Duration opTimeout,
                                String maxMemory, String maxMemoryPolicy) {
        this.client = client;
        this.opTimeout = opTimeout;
        this.maxMemory = maxMemory;
        this.maxMemoryPolicy = maxMemoryPolicy;
    }

    /** The shared sync command interface; connects on first use. Throws while Redis is down. */
    public RedisCommands<String, byte[]> sync() {
        StatefulRedisConnection<String, byte[]> conn = connection;
        if (conn == null) {
            conn = connectOnce();
        }
        return conn.sync();
    }

    private synchronized StatefulRedisConnection<String, byte[]> connectOnce() {
        if (connection != null) {
            return connection;
        }
        StatefulRedisConnection<String, byte[]> conn =
                client.connect(RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE));
        conn.setTimeout(opTimeout);              // no L2 op may ever wait past the budget
        applyEvictionConfig(conn);
        connection = conn;
        log.info("Cache Redis connected (Lettuce, command timeout {}ms)", opTimeout.toMillis());
        return conn;
    }

    /** Apply {@code maxmemory}/{@code maxmemory-policy} when configured; never fatal (fail open). */
    private void applyEvictionConfig(StatefulRedisConnection<String, byte[]> conn) {
        try {
            if (StringUtils.hasText(maxMemory)) {
                conn.sync().configSet("maxmemory", maxMemory.trim());
                log.info("Redis cache maxmemory set to {}", maxMemory.trim());
            }
            if (StringUtils.hasText(maxMemoryPolicy)) {
                conn.sync().configSet("maxmemory-policy", maxMemoryPolicy.trim());
                log.info("Redis cache maxmemory-policy set to {}", maxMemoryPolicy.trim());
            }
        } catch (RuntimeException e) {
            log.warn("Could not apply Redis eviction config (a managed Redis may forbid CONFIG SET); "
                    + "leaving the server's existing policy in place: {}", e.toString());
        }
    }

    @Override
    public void close() {
        StatefulRedisConnection<String, byte[]> conn = connection;
        if (conn != null) {
            conn.close();
        }
    }
}
