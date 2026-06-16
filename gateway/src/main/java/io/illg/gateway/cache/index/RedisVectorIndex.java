package io.illg.gateway.cache.index;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.illg.gateway.cache.CacheKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.args.SortingOrder;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.resps.ScanResult;
import redis.clients.jedis.search.FTCreateParams;
import redis.clients.jedis.search.FTSearchParams;
import redis.clients.jedis.search.IndexDataType;
import redis.clients.jedis.search.SearchResult;
import redis.clients.jedis.search.schemafields.SchemaField;
import redis.clients.jedis.search.schemafields.TagField;
import redis.clients.jedis.search.schemafields.VectorField;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Redis-backed {@link VectorIndex}: one RediSearch HNSW index over hashes, with KNN cosine search.
 * The production L2 backend — shared across gateway instances, unlike {@link InMemoryVectorIndex}.
 *
 * <h2>Layout</h2>
 * <p>Every entry is a Redis hash at key {@code illgcache:{namespace}:{id}} with fields:
 * <ul>
 *   <li>{@code vec} — the embedding as a little-endian FLOAT32 blob (DIM {@value #DIM}),</li>
 *   <li>{@code ns}  — a TAG = {@code hex(sha256(namespace))} so tenant/modality isolation
 *       (invariant #2) is a structural filter, free of escaping hazards,</li>
 *   <li>{@code meta} — JSON of the caller's metadata map (stored, not indexed).</li>
 * </ul>
 * A single index {@value #INDEX} (prefix {@value #PREFIX}) covers all namespaces; the {@code ns}
 * TAG filter scopes each query. Per-entry TTL is a native key {@code PEXPIRE}, so expiry is the
 * server's job and {@link #query} never sees a stale entry.
 *
 * <h2>Querying</h2>
 * <p>KNN returns the {@code topK} nearest by cosine <em>distance</em>; similarity is
 * {@code 1 - distance}. RediSearch does not threshold, so we drop hits below {@code threshold}
 * ourselves. Results already arrive nearest-first (sortBy distance ascending).
 *
 * <p>Instantiated by {@link io.illg.gateway.cache.CacheBackendConfig} only when
 * {@code illg.cache.vector-backend=redis}; the default build uses {@link InMemoryVectorIndex}.
 */
public class RedisVectorIndex implements VectorIndex {

    private static final Logger log = LoggerFactory.getLogger(RedisVectorIndex.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** all-MiniLM-L6-v2 / hashing embedder width — both share 384-d, so the index is fixed. */
    static final int DIM = 384;
    static final String INDEX = "illg-cache-idx";
    static final String PREFIX = "illgcache:";

    private static final String F_VEC = "vec";
    private static final String F_NS = "ns";
    private static final String F_META = "meta";
    private static final String SCORE = "vec_score";

    private final UnifiedJedis jedis;

    public RedisVectorIndex(UnifiedJedis jedis) {
        this.jedis = jedis;
        ensureIndex();
    }

    // ── Write ─────────────────────────────────────────────────────────────────────

    @Override
    public void upsert(String namespace, String id, float[] vector,
                       Map<String, String> metadata, Duration ttl) {
        byte[] key = key(namespace, id);
        Map<byte[], byte[]> hash = new LinkedHashMap<>();
        hash.put(utf8(F_VEC), toFloat32Bytes(vector));
        hash.put(utf8(F_NS), utf8(nsTag(namespace)));
        hash.put(utf8(F_META), utf8(writeMeta(metadata)));

        jedis.hset(key, hash);
        long millis = ttl.toMillis();
        // PEXPIRE with <= 0 deletes the key immediately, which is the correct "already expired" result.
        jedis.pexpire(key, Math.max(millis, 0));
    }

    // ── Read ────────────────────────────────────────────────────────────────────

    @Override
    public List<VectorHit> query(String namespace, float[] vector, int topK, double threshold) {
        if (vector.length != DIM) {
            return List.of(); // incomparable with the fixed-width index — never matches
        }
        String q = "(@" + F_NS + ":{" + nsTag(namespace) + "})=>[KNN " + topK + " @" + F_VEC
                + " $vec AS " + SCORE + "]";
        FTSearchParams params = FTSearchParams.searchParams()
                .addParam("vec", toFloat32Bytes(vector))
                .sortBy(SCORE, SortingOrder.ASC)   // cosine distance ascending == similarity descending
                .limit(0, topK)
                .returnFields(SCORE, F_META)
                .dialect(2);

        SearchResult result;
        try {
            result = jedis.ftSearch(INDEX, q, params);
        } catch (JedisDataException e) {
            log.debug("RediSearch query failed (treating as miss): {}", e.getMessage());
            return List.of();
        }

        List<VectorHit> hits = new ArrayList<>();
        for (var doc : result.getDocuments()) {
            String distStr = doc.getString(SCORE);
            if (distStr == null) {
                continue;
            }
            double similarity = 1.0 - Double.parseDouble(distStr);
            if (similarity < threshold) {
                continue; // RediSearch returns topK regardless of threshold; enforce it here
            }
            String id = stripKey(namespace, doc.getId());
            hits.add(new VectorHit(id, similarity, readMeta(doc.getString(F_META))));
        }
        // Already nearest-first from sortBy; keep that order after threshold filtering.
        return hits;
    }

    // ── Refresh (sliding TTL) ─────────────────────────────────────────────────────

    @Override
    public void refreshTtl(String namespace, String id, Duration ttl) {
        long millis = ttl.toMillis();
        if (millis > 0) {
            jedis.pexpire(key(namespace, id), millis); // no-op if the key is gone
        }
    }

    // ── Delete ────────────────────────────────────────────────────────────────────

    @Override
    public void deleteByPrefix(String namespacePrefix) {
        String pattern = PREFIX + namespacePrefix + "*";
        ScanParams scan = new ScanParams().match(pattern).count(500);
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

    // ── internals ───────────────────────────────────────────────────────────────

    /** Create the index if absent; idempotent across instances (the loser just sees "already exists"). */
    private void ensureIndex() {
        FTCreateParams createParams = FTCreateParams.createParams()
                .on(IndexDataType.HASH)
                .prefix(PREFIX);
        Map<String, Object> vecAttrs = new LinkedHashMap<>();
        vecAttrs.put("TYPE", "FLOAT32");
        vecAttrs.put("DIM", DIM);
        vecAttrs.put("DISTANCE_METRIC", "COSINE");
        List<SchemaField> schema = List.of(
                TagField.of(F_NS),
                VectorField.builder()
                        .fieldName(F_VEC)
                        .algorithm(VectorField.VectorAlgorithm.HNSW)
                        .attributes(vecAttrs)
                        .build());
        try {
            jedis.ftCreate(INDEX, createParams, schema);
            log.info("Created RediSearch index {} (prefix={}, dim={})", INDEX, PREFIX, DIM);
        } catch (JedisDataException e) {
            String msg = e.getMessage() == null ? "" : e.getMessage().toLowerCase();
            if (msg.contains("already exists")) {
                log.debug("RediSearch index {} already exists — reusing", INDEX);
            } else if (msg.contains("unknown command")) {
                // Redis is reachable but lacks the RediSearch module (FT.CREATE is unknown). Same
                // invariant as an outage: degrade to fail-open instead of crashing boot. Every L2 op
                // then misses/no-ops until a RediSearch-capable Redis is used. Run redis/redis-stack
                // (RediSearch + vector) to enable the semantic layer.
                log.warn("Redis is missing the RediSearch module (FT.CREATE unknown) — L2 semantic "
                        + "cache degraded to fail-open. Use redis/redis-stack to enable it: {}", e.toString());
            } else {
                throw e;
            }
        } catch (JedisConnectionException e) {
            // Invariant: the cache must never break gateway availability. If Redis is unreachable at
            // startup, do NOT fail bean creation — start degraded. Every L2 op then fails open
            // (CacheService swallows the connection error → miss/no-op) until Redis returns.
            log.warn("Redis unreachable at startup — L2 semantic cache degraded to fail-open "
                    + "(index will be created on a later boot once Redis is reachable): {}", e.toString());
        }
    }

    private static byte[] key(String namespace, String id) {
        return utf8(PREFIX + namespace + ":" + id);
    }

    /** Recover the caller's id from the full Redis key {@code illgcache:{namespace}:{id}}. */
    private static String stripKey(String namespace, String fullKey) {
        String head = PREFIX + namespace + ":";
        return fullKey.startsWith(head) ? fullKey.substring(head.length()) : fullKey;
    }

    /** Hashed, escaping-safe tag for the namespace (hex over a-f0-9 only). */
    private static String nsTag(String namespace) {
        return CacheKeys.hex(CacheKeys.sha256(namespace));
    }

    /** float[] → little-endian FLOAT32 byte blob (RediSearch FLOAT32 wire format). */
    private static byte[] toFloat32Bytes(float[] v) {
        ByteBuffer buf = ByteBuffer.allocate(v.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (float x : v) {
            buf.putFloat(x);
        }
        return buf.array();
    }

    private static String writeMeta(Map<String, String> metadata) {
        try {
            return JSON.writeValueAsString(metadata);
        } catch (Exception e) {
            throw new IllegalStateException("metadata serialisation failed", e);
        }
    }

    private static Map<String, String> readMeta(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return JSON.readValue(json, new TypeReference<Map<String, String>>() { });
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
