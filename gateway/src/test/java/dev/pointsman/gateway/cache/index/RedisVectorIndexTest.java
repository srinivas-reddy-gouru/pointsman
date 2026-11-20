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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Verifies {@link RedisVectorIndex} against a real {@code redis/redis-stack} (RediSearch) — it
 * mirrors the {@link InMemoryVectorIndex} contract but with 384-d vectors, since the Redis index
 * width is fixed at {@value RedisVectorIndex#DIM}.
 *
 * <p>Owns a disposable, pinned Redis Stack container. Docker is required: unavailable
 * infrastructure fails this suite rather than silently removing its cases. No connection to
 * a development Redis or fixed host port is permitted; each test may clear only this container.
 */
@Testcontainers
class RedisVectorIndexTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(
            "redis/redis-stack-server:7.4.0-v8@sha256:798ab84d9f266936b034ab11c4d04a2b8e4b441884c5aa7d17ac951eefdf742a")
            .withExposedPorts(6379);

    private static final Duration TTL = Duration.ofHours(1);
    private static final int DIM = 384;

    private static io.lettuce.core.RedisClient client;
    private static CacheRedisConnection redis;
    private RedisVectorIndex index;

    @BeforeAll
    static void connect() {
        client = io.lettuce.core.RedisClient.create(
                io.lettuce.core.RedisURI.create(REDIS.getHost(), REDIS.getMappedPort(6379)));
        redis = new CacheRedisConnection(client, Duration.ofSeconds(2), "", "");
        redis.sync().ping();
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

    /** The document guard reads this count; it must follow writes and deletes. */
    @Test
    void documentCountFollowsWritesAndDeletes() {
        assertThat(index.documentCount()).isZero();
        index.upsert("t:sem:text", "id1", basis(0), Map.of(), TTL);
        index.upsert("t:sem:text", "id2", basis(1), Map.of(), TTL);
        index.upsert("u:sem:text", "id3", basis(2), Map.of(), TTL);
        await().atMost(Duration.ofSeconds(5)).until(() -> index.documentCount() == 3);
        index.deleteByPrefix("t:");
        await().atMost(Duration.ofSeconds(5)).until(() -> index.documentCount() == 1);
    }

    @Test
    void theCountFromIndexInfoAgreesWithTheFullQueryItReplaced() {
        // documentCount() reads num_docs from FT.INFO in constant time instead of running a query that matches
        // every document. The two must agree, INCLUDING after deletions: the query's cost grows with deleted
        // doc ids, which is the whole reason for the change, and a count that drifted with them would be worse
        // than the slow call it replaced.
        assertThat(index.documentCount()).isEqualTo(index.documentCountByFullQuery());

        for (int i = 0; i < 12; i++) {
            index.upsert("t:sem:text", "id" + i, basis(i % 8), Map.of(), TTL);
        }
        await().atMost(Duration.ofSeconds(5)).until(() -> index.documentCount() == 12);
        assertThat(index.documentCountByFullQuery()).isEqualTo(12);

        // Delete most of them, so live documents and allocated doc ids diverge the way a TTL makes them diverge.
        index.deleteByPrefix("t:sem:text:id1");
        await().atMost(Duration.ofSeconds(5)).until(
                () -> index.documentCount() == index.documentCountByFullQuery());
        assertThat(index.documentCount()).isEqualTo(index.documentCountByFullQuery());
    }

    @Test
    void theCountFromIndexInfoAgreesWithTheFullQueryAfterEntriesEXPIRE() {
        // Deletion is the easy case. PRODUCTION removes documents by expiry, which Redis does lazily, and the
        // whole reason the count moved to FT.INFO is that a time-to-live leaves the index full of dead ids.
        // If num_docs counted expired-but-unreclaimed documents while the query did not, the gate would read a
        // store as fuller than it is - and this is the only place that difference would show up.
        long before = index.documentCount();
        for (int i = 0; i < 8; i++) {
            index.upsert("t:sem:text", "live" + i, basis(i % 8), Map.of(), TTL);
        }
        for (int i = 0; i < 8; i++) {
            index.upsert("t:sem:text", "doomed" + i, basis(i % 8), Map.of(), Duration.ofMillis(300));
        }
        await().atMost(Duration.ofSeconds(10)).until(() -> index.documentCount() == before + 8);
        assertThat(index.documentCount())
                .as("after the short-lived entries expire, both counts see the same index")
                .isEqualTo(index.documentCountByFullQuery());
    }

    @Test
    void aMissingSearchIndexIsAnErrorRatherThanAHealthyMiss() {
        // Simulate loss of the index after bootstrap. The orchestrator must observe the
        // command failure so it can count it, fail open and trip the shared L2 breaker.
        redis.sync().flushall();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> index.query("t:sem:text", basis(0), 5, 0.92))
                .isInstanceOf(io.lettuce.core.RedisCommandExecutionException.class);
    }

    @Test
    void malformedMetadataIsAnErrorRatherThanAnEmptyMetadataHit() {
        index.upsert("t:sem:text", "id1", basis(0), Map.of(), TTL);
        await().atMost(Duration.ofSeconds(5))
                .until(() -> index.query("t:sem:text", basis(0), 5, 0.92), h -> !h.isEmpty());
        redis.sync().hset("pointsmancache:t:sem:text:id1", "meta",
                "{".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> index.query("t:sem:text", basis(0), 5, 0.92))
                .isInstanceOf(io.lettuce.core.RedisException.class).hasMessageContaining("invalid metadata");
    }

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
    void nonexpiringNearestNeighbourSurvivesSiblingExpiry() throws Exception {
        String ns = "expiry:sem:text";
        index.upsert(ns, "neighbour", basis(0), Map.of(), TTL);
        for (int i = 0; i < 3; i++) index.upsert(ns, "exp" + i, nudged(0, i), Map.of(), TTL);
        index.upsert("other:sem:text", "other-tenant", basis(0), Map.of(), TTL);
        await().atMost(Duration.ofSeconds(5))
                .until(() -> index.query(ns, basis(0), 4, 0.9), h -> h.size() == 4);
        for (int i = 0; i < 3; i++) redis.sync().pexpire("pointsmancache:" + ns + ":exp" + i, 300);
        long deadline = System.nanoTime() + Duration.ofSeconds(1).toNanos();
        do {
            List<VectorIndex.VectorHit> hits = index.query(ns, basis(0), 4, 0.9);
            assertThat(hits).extracting(VectorIndex.VectorHit::id).contains("neighbour").doesNotContain("other-tenant");
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(index.query(ns, basis(0), 4, 0.9))
                        .extracting(VectorIndex.VectorHit::id).containsExactly("neighbour"));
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
