package dev.pointsman.gateway.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.pointsman.gateway.api.FeedbackController;
import dev.pointsman.gateway.cache.CacheProperties;
import dev.pointsman.gateway.cache.CacheThresholds;
import dev.pointsman.gateway.cache.SemanticCache;
import dev.pointsman.gateway.cache.embed.ContentEmbedder;
import dev.pointsman.gateway.cache.embed.HashingTextEmbedder;
import dev.pointsman.gateway.cache.index.InMemoryVectorIndex;
import dev.pointsman.gateway.cache.store.CaffeineResponseStore;
import dev.pointsman.gateway.cache.verify.AcceptingHitVerifier;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import dev.pointsman.gateway.cache.embed.HostedTextEmbedder;
import dev.pointsman.gateway.redis.RedisBreaker;
import dev.pointsman.gateway.routing.DeploymentRegistry;
import dev.pointsman.gateway.routing.bandit.PolicyClient;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.web.reactive.function.client.WebClient;

/**
 * The seventh census group: small compiled-in numbers, each now a scalar setting at exactly its
 * shipped value. Every pin here says two things: the default did not move, and the configured
 * value is the one the code acts on.
 */
class LiftedSmallKnobsTest {

    @Test
    @DisplayName("Redis breaker: five failures / 1s shipped (10s until the v1 ruling of 26 Sep 2026); a configured threshold is what opens it")
    void redisBreaker() {
        RedisBreaker shipped = new RedisBreaker();
        assertThat(shipped.failureThreshold()).isEqualTo(5);
        assertThat(shipped.openMillis()).isEqualTo(1_000L);

        RedisBreaker tight = new RedisBreaker(2, 1L);
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> tight.call("op", () -> {
                throw new QueryTimeoutException("hang");
            })).isInstanceOf(QueryTimeoutException.class);
        }
        assertThat(tight.state()).isIn("open", "half-open");
        assertThatThrownBy(() -> new RedisBreaker(0, 10L)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("latency EWMA: alpha 0.3 shipped; alpha 1.0 makes the estimate the last sample")
    void ewmaAlpha() {
        DeploymentRegistry shipped = new DeploymentRegistry();
        assertThat(shipped.alpha()).isEqualTo(0.3);
        shipped.started("d");
        shipped.finished("d", 100, true);
        shipped.started("d");
        shipped.finished("d", 200, true);
        assertThat(shipped.latencyMillis("d").orElseThrow()).isEqualTo(130.0);

        DeploymentRegistry memoryless = new DeploymentRegistry(1.0);
        memoryless.started("d");
        memoryless.finished("d", 100, true);
        memoryless.started("d");
        memoryless.finished("d", 200, true);
        assertThat(memoryless.latencyMillis("d").orElseThrow()).isEqualTo(200.0);
        assertThatThrownBy(() -> new DeploymentRegistry(0.0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new DeploymentRegistry(1.5)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("hosted embedder reprobe: 30s shipped, configured value carried")
    void hostedReprobe() {
        assertThat(new HostedTextEmbedder("http://localhost:9", "m", 512, null, 100).reprobeIntervalMs())
                .isEqualTo(30_000L);
        assertThat(new HostedTextEmbedder("http://localhost:9", "m", 512, null, 100, 7_000L).reprobeIntervalMs())
                .isEqualTo(7_000L);
    }

    @Test
    @DisplayName("learner breaker: 50% / 10s shipped; the configured pair is what the breaker is built with")
    void policyClientBreaker() {
        try (PolicyClient shipped = new PolicyClient(WebClient.builder(),
                     new PolicyServiceEndpoint("http://localhost:0"), 50, 50f, 10L);
             PolicyClient tuned = new PolicyClient(WebClient.builder(),
                     new PolicyServiceEndpoint("http://localhost:0"), 50, 33f, 7L)) {
            assertThat(shipped.breakerConfig().getFailureRateThreshold()).isEqualTo(50f);
            assertThat(shipped.breakerConfig().getWaitIntervalFunctionInOpenState().apply(1)).isEqualTo(10_000L);
            assertThat(tuned.breakerConfig().getFailureRateThreshold()).isEqualTo(33f);
            assertThat(tuned.breakerConfig().getWaitIntervalFunctionInOpenState().apply(1)).isEqualTo(7_000L);
        }
    }

    private static SemanticCache semanticCache(Integer topK) {
        CacheProperties p = new CacheProperties(true, "exact", "v1", 20, false,
                new CacheProperties.L1(100, 15), new CacheProperties.L2(24, 0.85),
                Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, "hashing-text-v1", false)),
                Map.of());
        CacheThresholds thresholds = new CacheThresholds(new org.springframework.mock.env.MockEnvironment(), p);
        List<ContentEmbedder> embedders = List.of(new HashingTextEmbedder());
        return topK == null
                ? new SemanticCache(embedders, new InMemoryVectorIndex(), new CaffeineResponseStore(100, Duration.ofHours(1)),
                        new AcceptingHitVerifier(), thresholds, true, p, 1000)
                : new SemanticCache(embedders, new InMemoryVectorIndex(), new CaffeineResponseStore(100, Duration.ofHours(1)),
                        new AcceptingHitVerifier(), thresholds, true, p, 1000, topK);
    }

    @Test
    @DisplayName("semantic lookup top-k: 10 shipped; the configured value is what the index is asked for")
    void queryTopK() {
        assertThat(semanticCache(null).queryTopK()).isEqualTo(10);
        assertThat(semanticCache(3).queryTopK()).isEqualTo(3);
        assertThatThrownBy(() -> semanticCache(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("feedback window: 60s shipped; the Retry-After is the window, not a literal")
    void feedbackWindow() {
        FeedbackController shipped = new FeedbackController(Optional.empty(), 5, 60);
        assertThat(shipped.feedbackWindowSeconds()).isEqualTo(60);
        FeedbackController tuned = new FeedbackController(Optional.empty(), 5, 7);
        assertThat(tuned.retryAfterHeaderValue()).isEqualTo("7");
        assertThatThrownBy(() -> new FeedbackController(Optional.empty(), 5, 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
