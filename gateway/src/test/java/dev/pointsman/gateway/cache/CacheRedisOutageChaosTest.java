package dev.pointsman.gateway.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.cache.content.ContentExtractor;
import dev.pointsman.gateway.cache.embed.ContentEmbedder;
import dev.pointsman.gateway.cache.embed.HashingTextEmbedder;
import dev.pointsman.gateway.cache.fingerprint.Fingerprinter;
import dev.pointsman.gateway.cache.fingerprint.TextFingerprinter;
import dev.pointsman.gateway.cache.index.RedisVectorIndex;
import dev.pointsman.gateway.cache.store.RedisResponseStore;
import dev.pointsman.gateway.cache.verify.AcceptingHitVerifier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;


import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Chaos test (milestone invariant: "a cache outage must never break gateway traffic"). It points the
 * Redis backend at a <strong>guaranteed-closed</strong> port — simulating Redis being completely down —
 * and asserts the cache constructs, fails open, and that L1 keeps serving. Deterministic and
 * Docker-free: connecting to a closed local port is refused immediately.
 */
class CacheRedisOutageChaosTest {

    private static final CacheService.CacheControl DEFAULT = CacheService.CacheControl.DEFAULT;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private CacheRedisConnection deadRedis;
    private io.lettuce.core.RedisClient deadClient;

    @BeforeEach
    void pointAtADownRedis() throws IOException {
        int closedPort;
        try (ServerSocket s = new ServerSocket(0)) {
            closedPort = s.getLocalPort(); // free port, released as soon as this block exits → connections refused
        }
        deadClient = io.lettuce.core.RedisClient.create(
                io.lettuce.core.RedisURI.create("127.0.0.1", closedPort));
        deadRedis = new CacheRedisConnection(deadClient, java.time.Duration.ofMillis(200), "", "");
    }

    @AfterEach
    void close() {
        if (deadRedis != null) {
            deadRedis.close();
        }
        if (deadClient != null) {
            deadClient.shutdown();
        }
    }

    @Test
    void redisDownAtStartupDoesNotPreventConstruction() {
        // A down Redis at construction must not throw (lazy connect) → gateway boots degraded.
        assertThatCode(() -> new RedisVectorIndex(deadRedis)).doesNotThrowAnyException();
    }

    @Test
    void redisOutageFailsOpenAndL1StillServes() {
        CacheService svc = serviceBackedByDownRedis();
        ChatCompletionRequest r = req("What is a circuit breaker in Spring Boot?");

        // store must not throw even though every Redis write fails…
        assertThatCode(() -> svc.store(r, resp("Paris."), "_anon", DEFAULT)).doesNotThrowAnyException();

        // …an identical repeat still HITS L1 (Caffeine is in-process, unaffected by the Redis outage)…
        CacheResult exact = svc.lookup(r, "_anon", DEFAULT);
        assertThat(exact.source()).isEqualTo("HIT-L1");

        // …and a paraphrase (would need L2/Redis) cleanly MISSES — fail open, no exception, traffic proceeds.
        CacheResult paraphrase = svc.lookup(req("What is a circuit breaker in Spring Boot"), "_anon", DEFAULT);
        assertThat(paraphrase.hit()).isFalse();
    }

    // ── fixtures ─────────────────────────────────────────────────────────────────

    private CacheService serviceBackedByDownRedis() {
        CacheProperties props = props();
        ContentExtractor extractor = new ContentExtractor();
        List<Fingerprinter> fps = List.of(new TextFingerprinter());
        ExactMatchCache l1 = new ExactMatchCache(props, true); // in-process Caffeine — survives the outage
        RedisVectorIndex index = new RedisVectorIndex(deadRedis);
        RedisResponseStore store = new RedisResponseStore(deadRedis, MAPPER);
        CacheThresholds thresholds = new CacheThresholds(new MockEnvironment(), props);
        SemanticCache l2 = new SemanticCache(List.<ContentEmbedder>of(new HashingTextEmbedder()),
                index, store, new AcceptingHitVerifier(), thresholds, true, props);
        TemperatureCachePolicy tempPolicy = new TemperatureCachePolicy(new MockEnvironment(), props);
        ContextResolver contextResolver = new ContextResolver(extractor, new ContextCachePolicy(new MockEnvironment()),
                new CacheContextClient(new dev.pointsman.gateway.config.PolicyServiceEndpoint("http://localhost:0"), 50), new SimpleMeterRegistry());
        return new CacheService(props, extractor, fps, l1, l2, new SingleFlight(60_000), tempPolicy,
                contextResolver, new SimpleMeterRegistry(), CacheHitSampler.disabled(),
                io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry.ofDefaults(),
                dev.pointsman.gateway.observability.GatewayTracing.disabled(), true, 100);
    }

    private static CacheProperties props() {
        return new CacheProperties(true, "exact", "v1", 20, false,
                new CacheProperties.L1(10_000, 15),
                new CacheProperties.L2(24, 0.85),
                Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, "e", false)),
                Map.of());
    }

    private static ChatCompletionRequest req(String content) {
        return new ChatCompletionRequest("gpt-4o-mini", List.of(new ChatMessage("user", content)), 256, null, false);
    }

    private static ChatCompletionResponse resp(String content) {
        return new ChatCompletionResponse("chatcmpl-1", "chat.completion", 1L, "gpt-4o-mini",
                List.of(new ChatChoice(0, new ChatMessage("assistant", content), "stop")), new Usage(10, 8, 18));
    }
}
