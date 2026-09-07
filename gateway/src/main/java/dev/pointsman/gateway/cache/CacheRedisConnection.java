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

    /** The one-time cold-path budget. See {@link #runBootstrap}. */
    private final Duration bootstrapTimeout;

    public CacheRedisConnection(RedisClient client, Duration opTimeout,
                                String maxMemory, String maxMemoryPolicy) {
        this(client, opTimeout, maxMemory, maxMemoryPolicy, Duration.ofSeconds(5));
    }

    public CacheRedisConnection(RedisClient client, Duration opTimeout,
                                String maxMemory, String maxMemoryPolicy, Duration bootstrapTimeout) {
        this.client = client;
        this.opTimeout = opTimeout;
        this.maxMemory = maxMemory;
        this.maxMemoryPolicy = maxMemoryPolicy;
        this.bootstrapTimeout = bootstrapTimeout;
    }

    /**
     * Run a ONE-TIME cold-path command under its own budget instead of the request-path one.
     *
     * <p>The request-path budget ({@code pointsman.cache.l2.op-timeout-ms}, 50ms) is right for what
     * it is for: a lookup that must not delay a request, and an uncached read roughly doubles the
     * control plane's measured overhead, so it stays exactly where it is. It is the wrong number
     * for a one-time index creation on a JIT-cold JVM, and using it there produced a warning
     * claiming Redis was unreachable when Redis was fine - twice on an idle host, which ruled out
     * load. Boot work gets seconds; request work keeps its milliseconds.
     *
     * <p>Synchronized with {@link #connectOnce} and the timeout restored in a finally, so the
     * widened window cannot outlive the bootstrap call. Nothing serves traffic while this runs:
     * the callers are bean construction, which completes before the web server accepts a request.
     */
    /** The cold-path budget, for a message that has to name it. */
    public Duration bootstrapTimeout() {
        return bootstrapTimeout;
    }

    public synchronized <T> T runBootstrap(java.util.function.Function<RedisCommands<String, byte[]>, T> work) {
        StatefulRedisConnection<String, byte[]> conn = connection;
        if (conn == null) {
            conn = connectOnce();
        }
        conn.setTimeout(bootstrapTimeout);
        try {
            return work.apply(conn.sync());
        } finally {
            conn.setTimeout(opTimeout);   // back to the request-path budget, always
        }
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
        // The eviction CONFIG SET pair is cold-path work too - the SECOND caller that was sharing
        // the request-path budget, and it would have failed the same way for the same reason. It
        // runs under the bootstrap budget and the request budget is applied after, so every op
        // after this line is back on 50ms.
        conn.setTimeout(bootstrapTimeout);
        applyEvictionConfig(conn);
        conn.setTimeout(opTimeout);              // no L2 op may ever wait past the budget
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
