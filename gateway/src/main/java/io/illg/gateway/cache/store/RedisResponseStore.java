package io.illg.gateway.cache.store;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.params.SetParams;
import redis.clients.jedis.resps.ScanResult;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Redis-backed {@link ResponseStore}: the response body as JSON at {@code illgcache:resp:{id}} with
 * a native key TTL, sharing the {@link redis.clients.jedis.UnifiedJedis} connection with
 * {@link io.illg.gateway.cache.index.RedisVectorIndex}. Because both vectors and bodies now live in
 * the same shared Redis, a hit produced by one gateway instance is fully serveable by any other —
 * closing the multi-instance correctness gap.
 */
public class RedisResponseStore implements ResponseStore {

    private static final Logger log = LoggerFactory.getLogger(RedisResponseStore.class);

    /** Plain key (not a search index) — looked up by id, never queried. */
    static final String PREFIX = "illgcache:resp:";

    private final UnifiedJedis jedis;
    private final ObjectMapper json;

    public RedisResponseStore(UnifiedJedis jedis, ObjectMapper json) {
        this.jedis = jedis;
        this.json = json;
    }

    @Override
    public void put(String id, ChatCompletionResponse response, Duration ttl) {
        String body;
        try {
            body = json.writeValueAsString(response);
        } catch (JsonProcessingException e) {
            // Unserialisable response — skip the L2 body write (CacheService still fails open).
            throw new IllegalStateException("response serialisation failed", e);
        }
        long millis = ttl.toMillis();
        if (millis > 0) {
            jedis.set(PREFIX + id, body, SetParams.setParams().px(millis)); // atomic write + expiry
        } else {
            jedis.set(PREFIX + id, body);
        }
    }

    @Override
    public Optional<ChatCompletionResponse> get(String id) {
        String body = jedis.get(PREFIX + id);
        if (body == null) {
            return Optional.empty(); // absent or expired → miss
        }
        try {
            return Optional.of(json.readValue(body, ChatCompletionResponse.class));
        } catch (JsonProcessingException e) {
            // Corrupt or stale-format entry: treat as a miss rather than failing the lookup.
            log.debug("response store entry for {} is undeserialisable (treating as miss): {}", id, e.toString());
            return Optional.empty();
        }
    }

    @Override
    public void refreshTtl(String id, Duration ttl) {
        long millis = ttl.toMillis();
        if (millis > 0) {
            jedis.pexpire(PREFIX + id, millis); // no-op if the key is gone
        }
    }

    @Override
    public void clear() {
        ScanParams scan = new ScanParams().match(PREFIX + "*").count(500);
        String cursor = ScanParams.SCAN_POINTER_START;
        do {
            ScanResult<String> page = jedis.scan(cursor, scan);
            List<String> keys = page.getResult();
            if (!keys.isEmpty()) {
                jedis.del(keys.toArray(new String[0]));
            }
            cursor = page.getCursor();
        } while (!ScanParams.SCAN_POINTER_START.equals(cursor));
    }
}
