package dev.pointsman.gateway.cache.index;

import dev.pointsman.gateway.cache.CacheRedisConnection;
import dev.pointsman.gateway.cache.L2WriteAdmission;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScanArgs;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Duration;
import java.util.Map;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The Redis tier's bound against a real Redis Stack (15 September four-hour soak). Two claims the bound rests on and a
 * stub cannot prove: the store check reads the cache Redis's own configuration, and a memory-bounded cache Redis that
 * evicts cache hashes also removes them from the RediSearch index, so the document guard's count stays true.
 *
 * <p>Owns a disposable, pinned Redis Stack container, as {@link RedisVectorIndexTest} does.
 */
@Testcontainers
class L2WriteAdmissionRedisTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(
            "redis/redis-stack-server:7.4.0-v8@sha256:798ab84d9f266936b034ab11c4d04a2b8e4b441884c5aa7d17ac951eefdf742a")
            .withExposedPorts(6379);

    private static RedisClient client;
    private static CacheRedisConnection redis;
    private RedisVectorIndex index;

    @BeforeAll
    static void connect() {
        client = RedisClient.create(RedisURI.create(REDIS.getHost(), REDIS.getMappedPort(6379)));
        redis = new CacheRedisConnection(client, Duration.ofSeconds(5), "", "");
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
    void unboundedAndEmpty() {
        redis.sync().configSet("maxmemory", "0");
        redis.sync().configSet("maxmemory-policy", "noeviction");
        redis.sync().flushall();
        index = new RedisVectorIndex(redis);
    }

    private L2WriteAdmission admission(String mode) {
        return new L2WriteAdmission(index::documentCount,
                () -> redis.sync().configGet("maxmemory", "maxmemory-policy"),
                1_000_000, mode, new SimpleMeterRegistry());
    }

    @Test
    void theStoreCheckReadsTheCacheRedisItself() {
        L2WriteAdmission admission = admission("enforce");
        admission.check();
        assertThat(admission.admitsWrite()).as("no maxmemory, noeviction").isFalse();
        assertThat(admission.reason()).isEqualTo("store_checks");

        redis.sync().configSet("maxmemory", "64mb");
        admission.check();
        assertThat(admission.admitsWrite()).as("a memory bound that never evicts is no bound").isFalse();

        redis.sync().configSet("maxmemory-policy", "allkeys-lru");
        admission.check();
        assertThat(admission.admitsWrite()).isTrue();
        assertThat(admission.health().getDetails()).containsEntry("storeChecksPassing", true);
    }

    @Test
    void evictedCacheEntriesLeaveTheIndex() {
        redis.sync().configSet("maxmemory", "24mb");
        redis.sync().configSet("maxmemory-policy", "allkeys-lru");
        Random random = new Random(7);
        int written = 0;
        for (int i = 0; i < 60_000 && evictedKeys() < 2_000; i++) {
            try {
                index.upsert("t:sem:text", "id" + i, randomVector(random), Map.of("q", "prompt " + i), Duration.ofHours(1));
                written++;
            } catch (RuntimeException outOfMemoryWhileEvicting) {
                // Redis refuses a write while eviction catches up; the bound is what is under test, not every write.
            }
        }
        assertThat(evictedKeys()).as("the memory bound evicted cache entries").isGreaterThan(0);
        assertThat(countKeys()).as("eviction removed cache hashes").isLessThan(written);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(index.documentCount()).as("the index holds exactly the hashes that remain").isEqualTo(countKeys()));
    }

    private static float[] randomVector(Random random) {
        float[] vector = new float[RedisVectorIndex.DIM];
        for (int i = 0; i < vector.length; i++) {
            vector[i] = (float) random.nextGaussian();
        }
        return vector;
    }

    private static long evictedKeys() {
        String stats = new String(redis.sync().info("stats").getBytes(java.nio.charset.StandardCharsets.UTF_8),
                java.nio.charset.StandardCharsets.UTF_8);
        for (String line : stats.split("\r?\n")) {
            if (line.startsWith("evicted_keys:")) {
                return Long.parseLong(line.substring("evicted_keys:".length()).trim());
            }
        }
        return 0;
    }

    private static long countKeys() {
        long count = 0;
        var cursor = redis.sync().scan(ScanArgs.Builder.matches(RedisVectorIndex.PREFIX + "*").limit(1000));
        while (true) {
            count += cursor.getKeys().size();
            if (cursor.isFinished()) {
                return count;
            }
            cursor = redis.sync().scan(cursor, ScanArgs.Builder.matches(RedisVectorIndex.PREFIX + "*").limit(1000));
        }
    }
}
