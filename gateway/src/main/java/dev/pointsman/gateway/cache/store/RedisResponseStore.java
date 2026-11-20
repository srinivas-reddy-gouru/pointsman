package dev.pointsman.gateway.cache.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.cache.CacheRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.KeyScanCursor;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.SetArgs;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Redis-backed {@link ResponseStore}: response bodies as JSON strings under {@value #PREFIX} keys
 * with a native key TTL, sharing the ONE Lettuce connection with the vector index —
 * multiplexed and command-timeout-bounded, never pooled, never parked (see
 * {@link dev.pointsman.gateway.cache.index.RedisVectorIndex} for why Jedis was retired).
 */
public class RedisResponseStore implements ResponseStore {

    private static final Logger log = LoggerFactory.getLogger(RedisResponseStore.class);
    static final String PREFIX = "pointsmanresp:";

    private final CacheRedisConnection redis;
    private final int scanCount;
    private final ObjectMapper objectMapper;

    public RedisResponseStore(CacheRedisConnection redis, ObjectMapper objectMapper) { this(redis, objectMapper, 500); }

    public RedisResponseStore(CacheRedisConnection redis, ObjectMapper objectMapper, int scanCount) {
        if (scanCount < 1) throw new IllegalArgumentException("pointsman.cache.redis-scan-count must be positive");
        this.scanCount = scanCount;
        this.redis = redis;
        this.objectMapper = objectMapper;
    }

    private RedisCommands<String, byte[]> cmd() {
        return redis.sync();
    }

    @Override
    public void put(String id, ChatCompletionResponse response, Duration ttl) {
        byte[] body;
        try {
            body = objectMapper.writeValueAsBytes(response);
        } catch (Exception e) {
            log.debug("response serialisation failed — not caching {}: {}", id, e.toString());
            return;
        }
        long millis = ttl.toMillis();
        if (millis > 0) {
            cmd().set(PREFIX + id, body, SetArgs.Builder.px(millis)); // atomic write + expiry
        } else {
            cmd().set(PREFIX + id, body);
        }
    }

    @Override
    public Optional<ChatCompletionResponse> get(String id) {
        byte[] body = cmd().get(PREFIX + id);
        if (body == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(objectMapper.readValue(body, ChatCompletionResponse.class));
        } catch (Exception e) {
            log.debug("cached response {} unreadable — treating as miss: {}", id, e.toString());
            return Optional.empty();
        }
    }

    @Override
    public void refreshTtl(String id, Duration ttl) {
        long millis = ttl.toMillis();
        if (millis > 0) {
            cmd().pexpire(PREFIX + id, millis); // no-op if the key is gone
        }
    }

    /**
     * Test/ops helper: remove every stored response (SCAN-based, safe on shared instances).
     *
     * <p><b>Not cluster-safe, and deliberately not guarded.</b> SCAN covers one node and the
     * multi-key DEL below is cross-slot, so both would break on a Redis Cluster. There is no
     * refusal here because this store CANNOT EXIST in a cluster deployment: it is conditional on
     * {@code vector-backend=redis}, which requires {@link dev.pointsman.gateway.cache.CacheRedisConnection},
     * which requires the {@code cacheRedisClient} bean - and that bean refuses at startup when
     * {@code pointsman.redis.cache.mode=cluster}. A guard here would describe a state the container
     * prevents, which reads as a real constraint and is not one.
     *
     * <p>Worth knowing that this IS operator-reachable, not only a test helper:
     * {@code DELETE /internal/cache} reaches it through {@code SemanticCache.invalidateAll}. So
     * without that startup refusal this would be a runtime break on a cluster rather than a
     * cosmetic one. If the L2 tier ever learns to speak cluster, this method needs a per-node scan
     * before that happens.
     */
    public void clear() {
        KeyScanCursor<String> cursor = cmd().scan(ScanArgs.Builder.matches(PREFIX + "*").limit(scanCount));
        while (true) {
            List<String> keys = cursor.getKeys();
            if (!keys.isEmpty()) {
                cmd().del(keys.toArray(new String[0]));
            }
            if (cursor.isFinished()) {
                break;
            }
            cursor = cmd().scan(cursor, ScanArgs.Builder.matches(PREFIX + "*").limit(scanCount));
        }
    }
}
