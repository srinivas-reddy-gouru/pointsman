package dev.pointsman.gateway.cache.index;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.cache.CacheKeys;
import dev.pointsman.gateway.cache.CacheRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.codec.StringCodec;
import io.lettuce.core.output.NestedMultiOutput;
import io.lettuce.core.protocol.CommandArgs;
import io.lettuce.core.protocol.ProtocolKeyword;
import io.lettuce.core.search.arguments.CreateArgs;
import io.lettuce.core.search.arguments.FieldArgs;
import io.lettuce.core.search.arguments.QueryDialects;
import io.lettuce.core.search.arguments.SearchArgs;
import io.lettuce.core.search.arguments.SortByArgs;
import io.lettuce.core.search.arguments.TagFieldArgs;
import io.lettuce.core.search.arguments.VectorFieldArgs;
import io.lettuce.core.KeyScanCursor;
import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisConnectionException;
import io.lettuce.core.RedisException;
import io.lettuce.core.ScanArgs;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Redis-backed {@link VectorIndex}: one RediSearch HNSW index over hashes, with KNN cosine search.
 * The production L2 backend — shared across gateway instances, unlike {@link InMemoryVectorIndex}.
 *
 * <h2>Client</h2>
 * <p><b>Lettuce</b> (lettuce-core 6.8+ ships the RediSearch commands natively) on ONE shared, thread-safe, multiplexed
 * connection — no pool, no per-request checkout. The previous Jedis client's default pool
 * (8 connections, INFINITE checkout wait) wedged request virtual threads en masse the moment Redis
 * slowed: every request parks on checkout, none ever times out, and the pile-up ends in heap
 * exhaustion. Lettuce pipelines all commands on the connection and the connection carries a hard
 * command timeout, so a slow Redis costs at most the budget — never a parked-forever thread
 * (the cache accelerates or steps aside; it never brakes).
 *
 * <h2>Layout</h2>
 * <p>Every entry is a Redis hash at key {@code pointsmancache:{namespace}:{id}} with fields:
 * <ul>
 *   <li>{@code vec} — the embedding as a little-endian FLOAT32 blob (DIM {@value #DIM}),</li>
 *   <li>{@code ns}  — a TAG = {@code hex(sha256(namespace))} so tenant/modality isolation
 *       (invariant #2) is a structural filter, free of escaping hazards,</li>
 *   <li>{@code meta} — JSON of the caller's metadata map (stored, not indexed).</li>
 * </ul>
 * A single index {@value #INDEX} (prefix {@value #PREFIX}) covers all namespaces; the {@code ns}
 * TAG filter scopes each query. Per-entry TTL is a native key {@code PEXPIRE}. A document may
 * expire while Redis loads a search result; {@link #query} skips its null payload and keeps
 * the other results.
 *
 * <h2>Querying</h2>
 * <p>KNN returns the {@code topK} nearest by cosine <em>distance</em>; similarity is
 * {@code 1 - distance}. RediSearch does not threshold, so we drop hits below {@code threshold}
 * ourselves. Results already arrive nearest-first (sortBy distance ascending).
 *
 * <p>Instantiated by {@link dev.pointsman.gateway.cache.CacheBackendConfig} only when
 * {@code pointsman.cache.vector-backend=redis}; the default build uses {@link InMemoryVectorIndex}.
 */
public class RedisVectorIndex implements VectorIndex {

    private static final Logger log = LoggerFactory.getLogger(RedisVectorIndex.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** all-MiniLM-L6-v2 / hashing embedder width — both share 384-d, so the index is fixed. */
    static final int DIM = 384;

    /** The schema width - fixed at index creation; SemanticCache refuses mismatched embedders. */
    @Override
    public int dimension() {
        return DIM;
    }
    static final String INDEX = "pointsman-cache-idx";
    static final String PREFIX = "pointsmancache:";

    private static final String F_VEC = "vec";
    private static final String F_NS = "ns";
    private static final String F_META = "meta";
    private static final String SCORE = "vec_score";

    private final CacheRedisConnection redis;
    private final int scanCount;

    public RedisVectorIndex(CacheRedisConnection redis) { this(redis, 500); }

    public RedisVectorIndex(CacheRedisConnection redis, int scanCount) {
        if (scanCount < 1) throw new IllegalArgumentException("pointsman.cache.redis-scan-count must be positive");
        this.scanCount = scanCount;
        this.redis = redis;
        ensureIndex();
    }

    /** The connection's codec, needed to build raw command arguments for FT.INFO. */
    private static final RedisCodec<String, byte[]> CODEC =
            RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE);
    private static final String NUM_DOCS = "num_docs";
    private final AtomicBoolean infoUnavailable = new AtomicBoolean();

    private RedisCommands<String, byte[]> cmd() {
        return redis.sync();
    }

    // ── Write ─────────────────────────────────────────────────────────────────────

    @Override
    public void upsert(String namespace, String id, float[] vector,
                       Map<String, String> metadata, Duration ttl) {
        String key = key(namespace, id);
        Map<String, byte[]> hash = new LinkedHashMap<>();
        hash.put(F_VEC, toFloat32Bytes(vector));
        hash.put(F_NS, utf8(nsTag(namespace)));
        hash.put(F_META, utf8(writeMeta(metadata)));

        cmd().hset(key, hash);
        long millis = ttl.toMillis();
        // PEXPIRE with <= 0 deletes the key immediately, which is the correct "already expired" result.
        if (millis > 0) {
            cmd().pexpire(key, millis);
        } else {
            cmd().del(key);
        }
    }

    // ── Read ────────────────────────────────────────────────────────────────────

    @Override
    public List<VectorHit> query(String namespace, float[] vector, int topK, double threshold) {
        if (vector.length != DIM) {
            return List.of(); // incomparable with the fixed-width index — never matches
        }
        String q = "(@" + F_NS + ":{" + nsTag(namespace) + "})=>[KNN " + topK + " @" + F_VEC
                + " $vec AS " + SCORE + "]";
        SearchArgs<String, byte[]> args = SearchArgs.<String, byte[]>builder()
                .param("vec", toFloat32Bytes(vector))
                .sortBy(SortByArgs.<String>builder().attribute(SCORE).build())   // distance asc (default)
                .limit(0, topK)
                .returnField(SCORE)
                .returnField(F_META)
                .dialect(QueryDialects.DIALECT2)
                .build();

        // Let CacheService's guarded L2 operation observe command errors. Returning an empty
        // result here would report a healthy miss, suppress the error metric and keep the
        // breaker probing a failed index. The orchestrator still fails open to the provider.
        RedisSearchReply reply = search(q, args);

        List<VectorHit> hits = new ArrayList<>();
        for (RedisSearchReply.Document doc : reply.documents()) {
            double similarity = 1.0 - doc.distance();
            if (similarity < threshold) {
                continue; // RediSearch returns topK regardless of threshold; enforce it here
            }
            String id = stripKey(namespace, doc.id());
            hits.add(new VectorHit(id, similarity, readMeta(doc.metadata())));
        }
        // Already nearest-first from sortBy; keep that order after threshold filtering.
        return hits;
    }

    // ── Refresh (sliding TTL) ─────────────────────────────────────────────────────

    @Override
    public void refreshTtl(String namespace, String id, Duration ttl) {
        long millis = ttl.toMillis();
        if (millis > 0) {
            cmd().pexpire(key(namespace, id), millis); // no-op if the key is gone
        }
    }

    // ── Size ──────────────────────────────────────────────────────────────────────

    /**
     * The documents the index holds now: a zero-row wildcard search, whose total is the index's document count. Read
     * by {@link dev.pointsman.gateway.cache.L2WriteAdmission} on its own schedule, never on the request path. Throws
     * while Redis is unreachable; the caller treats that as an unknown size.
     */
    public long documentCount() {
        Long fromInfo = numDocsFromIndexInfo();
        return fromInfo != null ? fromInfo : documentCountByFullQuery();
    }

    /**
     * The count as {@code FT.INFO} already holds it.
     *
     * <p>This used to be {@code FT.SEARCH <index> * LIMIT 0 0}, which asks RediSearch to RUN a query matching
     * every document. Its cost tracks the index's doc-id space rather than its live documents, and an index
     * under a time-to-live accumulates tombstones fast: measured on the 20 September six-hour run, 226,197 live
     * documents against a {@code max_doc_id} of 1,237,735, five deleted ids for every live one. The count query
     * cost about 21 ms there against a 50 ms op timeout, and it grew as the run went on - which is why write
     * availability decayed from 78 percent to 70 percent over three hours while the store's memory FELL and its
     * CPU sat at 13 percent. The store was never busy; the question was expensive to ask.
     *
     * <p>{@code FT.INFO} carries {@code num_docs} as a field of the index, so it answers in constant time:
     * 26 microseconds server-side against the query's 488, and the two agreed to within live churn when both
     * were read. Lettuce 6.8 exposes no {@code ftInfo}, hence the raw dispatch.
     *
     * @return the count, or null if FT.INFO could not be read or did not carry the field
     */
    private Long numDocsFromIndexInfo() {
        try {
            List<Object> reply = cmd().dispatch(SearchCommand.FT_INFO,
                    new NestedMultiOutput<>(CODEC), new CommandArgs<>(CODEC).add(INDEX));
            if (reply == null) {
                return null;
            }
            for (int i = 0; i + 1 < reply.size(); i++) {
                if (!NUM_DOCS.equals(asText(reply.get(i)))) {
                    continue;
                }
                Object value = reply.get(i + 1);
                if (value instanceof Long count) {
                    return count;
                }
                String text = asText(value);
                return text == null ? null : Long.parseLong(text.trim());
            }
            return null;
        } catch (RuntimeException e) {
            // Never fatal: the caller falls back to the query. Said once, because a per-check line would be
            // ten a minute, and silence would let a permanent regression look like a working optimisation.
            if (infoUnavailable.compareAndSet(false, true)) {
                log.warn("FT.INFO is unavailable for {} ({}); counting documents with a full query instead, "
                        + "which is slower and gets slower as the index accumulates deleted ids",
                        INDEX, e.toString());
            }
            return null;
        }
    }

    /** The original count, kept as the fallback and as the thing FT.INFO's answer is checked against in tests. */
    long documentCountByFullQuery() {
        return search("*", SearchArgs.<String, byte[]>builder().limit(0, 0).build()).count();
    }

    private RedisSearchReply search(String query, SearchArgs<String, byte[]> options) {
        CommandArgs<String, byte[]> arguments = new CommandArgs<>(CODEC).addKey(INDEX).addValue(utf8(query));
        options.build(arguments);
        return RedisSearchReply.parse(cmd().dispatch(SearchCommand.FT_SEARCH,
                RedisSearchReply.output(CODEC), arguments));
    }

    private static String asText(Object value) {
        if (value instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return value instanceof String text ? text : null;
    }

    /** FT.INFO is unavailable in Lettuce 6.8; FT.SEARCH needs null-preserving reply decoding. */
    private enum SearchCommand implements ProtocolKeyword {
        FT_INFO("FT.INFO"), FT_SEARCH("FT.SEARCH");

        private final byte[] bytes;

        SearchCommand(String wireName) {
            this.bytes = wireName.getBytes(StandardCharsets.US_ASCII);
        }

        @Override
        public byte[] getBytes() {
            return bytes;
        }
    }

    // ── Delete ────────────────────────────────────────────────────────────────────

    @Override
    public void deleteByPrefix(String namespacePrefix) {
        String pattern = PREFIX + namespacePrefix + "*";
        KeyScanCursor<String> cursor = cmd().scan(ScanArgs.Builder.matches(pattern).limit(scanCount));
        while (true) {
            List<String> keys = cursor.getKeys();
            if (!keys.isEmpty()) {
                cmd().del(keys.toArray(new String[0]));
            }
            if (cursor.isFinished()) {
                break;
            }
            cursor = cmd().scan(cursor, ScanArgs.Builder.matches(pattern).limit(scanCount));
        }
    }

    // ── internals ───────────────────────────────────────────────────────────────

    /** Create the index if absent; idempotent across instances (the loser just sees "already exists"). */
    private void ensureIndex() {
        try {
            List<FieldArgs<String>> schema = List.of(
                    TagFieldArgs.<String>builder().name(F_NS).build(),
                    VectorFieldArgs.<String>builder()
                            .name(F_VEC)
                            .hnsw()
                            .type(VectorFieldArgs.VectorType.FLOAT32)
                            .dimensions(DIM)
                            .distanceMetric(VectorFieldArgs.DistanceMetric.COSINE)
                            .build());
            // The bootstrap budget, not the request-path one: this is a one-time index creation on
            // a JIT-cold JVM, and 50ms is the number for a lookup that must not delay a request.
            redis.runBootstrap(cmd -> cmd.ftCreate(INDEX,
                    CreateArgs.<String, byte[]>builder()
                            .on(CreateArgs.TargetType.HASH)
                            .withPrefix(PREFIX)
                            .build(),
                    schema));
            log.info("Created RediSearch index {} (prefix={}, dim={})", INDEX, PREFIX, DIM);
        } catch (RedisCommandExecutionException e) {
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
        } catch (RedisConnectionException e) {
            // Invariant: the cache must never break gateway availability. If Redis is unreachable at
            // startup, do NOT fail bean creation — start degraded. Every L2 op then fails open
            // (CacheService swallows the connection error → miss/no-op) until Redis returns.
            log.warn("Redis unreachable at startup — L2 semantic cache degraded to fail-open "
                    + "(index will be created on a later boot once Redis is reachable): {}", e.toString());
        } catch (io.lettuce.core.RedisCommandTimeoutException e) {
            // SAY WHAT HAPPENED, NOT WHAT IT MIGHT MEAN. This class knows one thing: its own call
            // did not answer in time. It does NOT know Redis is unreachable, and it does NOT know
            // L2 is degraded - the index may well already exist, in which case every lookup after
            // this works normally. Claiming both was wrong in both directions twice on an idle
            // host, and an operator who acts on a false "unreachable" wastes the incident.
            log.warn("RediSearch index bootstrap timed out after {} - the index was NOT created on "
                    + "this boot. If it already exists (the usual case on a restart) L2 is serving "
                    + "normally and this line needs no action; if it does not, L2 lookups fail open "
                    + "as misses until a later boot creates it. What is NOT known here: whether "
                    + "Redis is reachable. Check with a lookup or FT.INFO before treating this as "
                    + "an outage: {}", redis.bootstrapTimeout(), e.toString());
        } catch (RedisException e) {
            log.warn("RediSearch index bootstrap failed — L2 degraded to fail-open: {}", e.toString());
        }
    }

    private static String key(String namespace, String id) {
        return PREFIX + namespace + ":" + id;
    }

    /** Recover the caller's id from the full Redis key {@code pointsmancache:{namespace}:{id}}. */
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
        try {
            Map<String, String> metadata = JSON.readValue(json, new TypeReference<Map<String, String>>() { });
            if (metadata == null) throw new IllegalArgumentException("null metadata");
            return metadata;
        } catch (Exception e) {
            throw new RedisException("Malformed FT.SEARCH reply: invalid metadata");
        }
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
