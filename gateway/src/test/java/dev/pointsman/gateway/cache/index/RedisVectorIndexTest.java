package dev.pointsman.gateway.cache.index;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import dev.pointsman.gateway.cache.CacheRedisConnection;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies {@link RedisVectorIndex} against a real {@code redis/redis-stack} (RediSearch) — it
 * mirrors the {@link InMemoryVectorIndex} contract but with 384-d vectors, since the Redis index
 * width is fixed at {@value RedisVectorIndex#DIM}.
 *
 * <h2>Running it</h2>
 * <p>The test connects to a Redis Stack at {@code POINTSMAN_TEST_REDIS} (default {@code localhost:6380})
 * and <em>skips</em> via {@link org.junit.jupiter.api.Assumptions} when none is reachable — so the
 * default {@code ./mvnw test} suite needs no Redis. To run it, start a server first:
 * <pre>docker run -d --name pointsman-redis-test -p 6380:6379 redis/redis-stack:latest</pre>
 * (Testcontainers is intentionally avoided here: the local Colima daemon trips docker-java's
 * API-version negotiation. A connect-or-skip test is more portable for this seam.)
 *
 * <p>Indexing in RediSearch is asynchronous, so reads use Awaitility to let HNSW catch up.
 */
class RedisVectorIndexTest {

    private static final Duration TTL = Duration.ofHours(1);
    private static final int DIM = 384;

    private static io.lettuce.core.RedisClient client;
    private static CacheRedisConnection redis;
    private RedisVectorIndex index;

    @BeforeAll
    static void connect() {
        String hostPort = System.getenv().getOrDefault("POINTSMAN_TEST_REDIS", "localhost:6380");
        String[] hp = hostPort.split(":");
        try {
            client = io.lettuce.core.RedisClient.create(
                    io.lettuce.core.RedisURI.create(hp[0], Integer.parseInt(hp[1])));
            CacheRedisConnection candidate =
                    new CacheRedisConnection(client, java.time.Duration.ofSeconds(2), "", "");
            candidate.sync().ping();
            redis = candidate;
        } catch (Exception e) {
            if (client != null) {
                client.shutdown();
            }
            client = null;
            redis = null;
        }
        assumeTrue(redis != null, "No Redis Stack reachable at POINTSMAN_TEST_REDIS (default localhost:6380) — skipping");
    }

    @AfterAll
    static void disconnect() {
        if (redis != null) {
            redis.close();
        }
        if (client != null) {
            client.shutdown();
        }
    }

    @BeforeEach
    void freshIndex() {
        redis.sync().flushall();
        index = new RedisVectorIndex(redis);
    }

    // ── helpers ──────────────────────────────────────────────────────────────────

    /** A unit vector that is 1.0 in slot {@code hot}, 0 elsewhere — orthogonal slots → cosine 0. */
    private static float[] basis(int hot) {
        float[] v = new float[DIM];
        v[hot] = 1f;
        return v;
    }

    private static float[] nudged(int hot, long seed) {
        float[] v = basis(hot);
        Random r = new Random(seed);
        for (int i = 0; i < DIM; i++) {
            v[i] += (float) (r.nextGaussian() * 0.001); // tiny noise — still ~cosine 1.0
        }
        return v;
    }

    private List<VectorIndex.VectorHit> queryEventually(String ns, float[] v, int topK, double threshold) {
        return await().atMost(Duration.ofSeconds(5))
                .until(() -> index.query(ns, v, topK, threshold), hits -> true);
    }

    // ── tests ─────────────────────────────────────────────────────────────────────

    @Test
    void exactVectorMatchesAboveThreshold() {
        float[] a = basis(0);
        index.upsert("t:sem:text", "id1", a, Map.of("k", "v"), TTL);

        List<VectorIndex.VectorHit> hits = await().atMost(Duration.ofSeconds(5))
                .until(() -> index.query("t:sem:text", a, 5, 0.92), h -> !h.isEmpty());

        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).id()).isEqualTo("id1");
        assertThat(hits.get(0).similarity()).isCloseTo(1.0, org.assertj.core.api.Assertions.within(1e-4));
        assertThat(hits.get(0).metadata()).containsEntry("k", "v");
    }

    @Test
    void orthogonalVectorBelowThresholdIsNotReturned() {
        index.upsert("t:sem:text", "id1", basis(0), Map.of(), TTL);
        // basis(1) is orthogonal → cosine 0, far below 0.92.
        assertThat(queryEventually("t:sem:text", basis(1), 5, 0.92)).isEmpty();
    }

    @Test
    void namespacesAreIsolated() {
        index.upsert("tenantA:sem:text", "id1", basis(0), Map.of(), TTL);
        await().atMost(Duration.ofSeconds(5))
                .until(() -> index.query("tenantA:sem:text", basis(0), 5, 0.92), h -> !h.isEmpty());
        assertThat(index.query("tenantB:sem:text", basis(0), 5, 0.92)).isEmpty();
    }

    @Test
    void expiredEntryIsNotReturned() {
        index.upsert("t:sem:text", "id1", basis(0), Map.of(), Duration.ZERO); // PEXPIRE 0 → deleted
        assertThat(queryEventually("t:sem:text", basis(0), 5, 0.0)).isEmpty();
    }

    @Test
    void hitsAreSortedByDescendingSimilarityAndTopKLimited() {
        index.upsert("t:sem:text", "near",  nudged(0, 42), Map.of(), TTL);
        index.upsert("t:sem:text", "exact", basis(0),      Map.of(), TTL);

        List<VectorIndex.VectorHit> hits = await().atMost(Duration.ofSeconds(5))
                .until(() -> index.query("t:sem:text", basis(0), 1, 0.0), h -> !h.isEmpty());

        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).id()).isEqualTo("exact"); // highest similarity wins under topK=1
    }

    @Test
    void deleteByPrefixRemovesTenantNamespaces() {
        index.upsert("tenantA:sem:text",  "id1", basis(0), Map.of(), TTL);
        index.upsert("tenantA:sem:image", "id2", basis(0), Map.of(), TTL);
        index.upsert("tenantB:sem:text",  "id3", basis(0), Map.of(), TTL);
        await().atMost(Duration.ofSeconds(5))
                .until(() -> index.query("tenantA:sem:text", basis(0), 5, 0.0), h -> !h.isEmpty());

        index.deleteByPrefix("tenantA:sem:");

        assertThat(queryEventually("tenantA:sem:text",  basis(0), 5, 0.0)).isEmpty();
        assertThat(queryEventually("tenantA:sem:image", basis(0), 5, 0.0)).isEmpty();
        assertThat(queryEventually("tenantB:sem:text",  basis(0), 5, 0.0)).hasSize(1);
    }

    @Test
    void refreshTtlExtendsTheKeyExpiry() {
        index.upsert("t:sem:text", "id1", basis(0), Map.of(), Duration.ofSeconds(30));
        String key = RedisVectorIndex.PREFIX + "t:sem:text:id1"; // key TTL is set synchronously on upsert
        long before = redis.sync().pttl(key);
        assertThat(before).isGreaterThan(0L);

        index.refreshTtl("t:sem:text", "id1", Duration.ofHours(2));

        assertThat(redis.sync().pttl(key)).isGreaterThan(before);
    }
}
