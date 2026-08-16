package dev.pointsman.gateway.cache.store;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.cache.CacheProperties;
import dev.pointsman.gateway.cache.CacheResult;
import dev.pointsman.gateway.cache.SemanticCache;
import dev.pointsman.gateway.cache.content.ContentPart;
import dev.pointsman.gateway.cache.embed.ContentEmbedder;
import dev.pointsman.gateway.cache.embed.HashingTextEmbedder;
import dev.pointsman.gateway.cache.index.RedisVectorIndex;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import dev.pointsman.gateway.cache.CacheRedisConnection;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies {@link RedisResponseStore} and — the point of the P0 fix — that with the Redis backend a
 * response written by one gateway instance is fully serveable by another (shared vectors AND bodies).
 *
 * <p>Connect-or-skip against {@code POINTSMAN_TEST_REDIS} (default {@code localhost:6380}); skipped when
 * no Redis Stack is reachable, so the default suite needs no Docker. Start one with:
 * {@code docker run -d -p 6380:6379 redis/redis-stack:latest}.
 */
class RedisResponseStoreTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration TTL = Duration.ofHours(1);

    private static io.lettuce.core.RedisClient client;
    private static CacheRedisConnection redis;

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
    void flush() {
        redis.sync().flushall();
    }

    private static ChatCompletionResponse response(String content) {
        return new ChatCompletionResponse("chatcmpl-1", "chat.completion", 1_700_000_000L, "gpt-4o-mini",
                List.of(new ChatChoice(0, new ChatMessage("assistant", content), "stop")),
                new Usage(10, 8, 18));
    }

    // ── store unit behaviour ────────────────────────────────────────────────────────

    @Test
    void roundTripsAResponse() {
        var store = new RedisResponseStore(redis, MAPPER);
        store.put("id1", response("Paris."), TTL);

        Optional<ChatCompletionResponse> got = store.get("id1");
        assertThat(got).isPresent();
        assertThat(got.get().choices().get(0).message().content()).isEqualTo("Paris.");
        assertThat(got.get().usage().totalTokens()).isEqualTo(18);
    }

    @Test
    void missingIdIsEmpty() {
        assertThat(new RedisResponseStore(redis, MAPPER).get("nope")).isEmpty();
    }

    @Test
    void writesAnExpiry() {
        new RedisResponseStore(redis, MAPPER).put("id1", response("Paris."), TTL);
        assertThat(redis.sync().pttl(RedisResponseStore.PREFIX + "id1")).isGreaterThan(0L);
    }

    @Test
    void refreshTtlExtendsTheExpiry() {
        var store = new RedisResponseStore(redis, MAPPER);
        store.put("id1", response("Paris."), Duration.ofSeconds(30));
        long before = redis.sync().pttl(RedisResponseStore.PREFIX + "id1");

        store.refreshTtl("id1", Duration.ofHours(2));

        assertThat(redis.sync().pttl(RedisResponseStore.PREFIX + "id1")).isGreaterThan(before);
    }

    @Test
    void clearRemovesEveryResponse() {
        var store = new RedisResponseStore(redis, MAPPER);
        store.put("id1", response("a"), TTL);
        store.put("id2", response("b"), TTL);

        store.clear();

        assertThat(store.get("id1")).isEmpty();
        assertThat(store.get("id2")).isEmpty();
    }

    // ── the P0 proof: cross-instance sharing ─────────────────────────────────────────

    @Test
    void responseStoredByOneInstanceIsServedByAnother() {
        CacheProperties props = props();
        List<ContentPart> parts = List.of(new ContentPart.TextPart("What is the capital of France?"));

        // Instance A writes the vector + body to Redis.
        SemanticCache instanceA = new SemanticCache(
                List.<ContentEmbedder>of(new HashingTextEmbedder()),
                new RedisVectorIndex(redis), new RedisResponseStore(redis, MAPPER),
                new dev.pointsman.gateway.cache.verify.AcceptingHitVerifier(),
                new dev.pointsman.gateway.cache.CacheThresholds(new org.springframework.mock.env.MockEnvironment(), props), true, props);
        instanceA.store(parts, "_anon", "scopeX", response("Paris."));

        // Instance B has its OWN index + response-store objects (no shared in-process state),
        // pointing at the same Redis. Before the fix it would find the vector but get a null body.
        SemanticCache instanceB = new SemanticCache(
                List.<ContentEmbedder>of(new HashingTextEmbedder()),
                new RedisVectorIndex(redis), new RedisResponseStore(redis, MAPPER),
                new dev.pointsman.gateway.cache.verify.AcceptingHitVerifier(),
                new dev.pointsman.gateway.cache.CacheThresholds(new org.springframework.mock.env.MockEnvironment(), props), true, props);

        Optional<CacheResult> hit = await().atMost(Duration.ofSeconds(5))
                .until(() -> instanceB.lookup(parts, "_anon", "scopeX"), Optional::isPresent);

        assertThat(hit).isPresent();
        assertThat(hit.get().response().choices().get(0).message().content()).isEqualTo("Paris.");
    }

    private static CacheProperties props() {
        return new CacheProperties(true, "exact", "v1", 20, false,
                new CacheProperties.L1(10_000, 15),
                new CacheProperties.L2(24, 0.85),
                Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, "hashing-text-v1", false)),
                Map.of());
    }
}
