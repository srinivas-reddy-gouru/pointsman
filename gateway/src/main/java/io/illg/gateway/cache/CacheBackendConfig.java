package io.illg.gateway.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.illg.gateway.cache.embed.ContentEmbedder;
import io.illg.gateway.cache.embed.HashingTextEmbedder;
import io.illg.gateway.cache.embed.MiniLmTextEmbedder;
import io.illg.gateway.cache.index.InMemoryVectorIndex;
import io.illg.gateway.cache.index.RedisVectorIndex;
import io.illg.gateway.cache.index.VectorIndex;
import io.illg.gateway.cache.store.CaffeineResponseStore;
import io.illg.gateway.cache.store.RedisResponseStore;
import io.illg.gateway.cache.store.ResponseStore;
import io.illg.gateway.cache.verify.AcceptingHitVerifier;
import io.illg.gateway.cache.verify.HitVerifier;
import io.illg.gateway.cache.verify.LexicalOverlapHitVerifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.transformers.TransformersEmbeddingModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.UnifiedJedis;

import java.time.Duration;

/**
 * Wires the two swappable L2 seams — {@link VectorIndex} and the text {@link ContentEmbedder} —
 * from configuration, so the production backends drop in without touching {@code SemanticCache}.
 *
 * <p>Two independent selectors under {@code illg.cache}, each defaulting to the dependency-free
 * implementation so the default build and the whole test suite need no Redis and no model download:
 * <ul>
 *   <li>{@code vector-backend}: {@code memory} (default) → {@link InMemoryVectorIndex};
 *       {@code redis} → {@link RedisVectorIndex} over a {@link JedisPooled}.</li>
 *   <li>{@code embedder}: {@code hashing} (default) → {@link HashingTextEmbedder};
 *       {@code minilm} → {@link MiniLmTextEmbedder} backed by a locally-run all-MiniLM-L6-v2 ONNX
 *       model (~90 MB, downloaded once at startup).</li>
 * </ul>
 * The two beans the defaults replace used to carry {@code @Component}; centralising creation here
 * makes the choice mutually exclusive and prevents two candidates from satisfying one injection point.
 */
@Configuration
public class CacheBackendConfig {

    private static final Logger log = LoggerFactory.getLogger(CacheBackendConfig.class);

    // ── VectorIndex (L2 vector store) ─────────────────────────────────────────────

    @Bean
    @ConditionalOnProperty(name = "illg.cache.vector-backend", havingValue = "memory", matchIfMissing = true)
    VectorIndex inMemoryVectorIndex() {
        log.info("L2 vector backend: in-memory (illg.cache.vector-backend=memory)");
        return new InMemoryVectorIndex();
    }

    @Bean
    @ConditionalOnProperty(name = "illg.cache.vector-backend", havingValue = "redis")
    VectorIndex redisVectorIndex(UnifiedJedis cacheJedis) {
        log.info("L2 vector backend: Redis RediSearch (illg.cache.vector-backend=redis)");
        return new RedisVectorIndex(cacheJedis);
    }

    /**
     * Dedicated Jedis client for the cache index. Separate from any Spring Data Redis template so
     * the cache owns its connection lifecycle. Only created when the Redis backend is selected.
     *
     * <p>Eviction: RediSearch entries already carry per-key TTL. For overflow before TTL the right
     * lever is Redis's own {@code maxmemory} + {@code maxmemory-policy} (research consensus: TTL as
     * the default, plus LRU/LFU for memory pressure — LFU when there's a hot set, which is typical
     * for an LLM Q&A cache). When configured we apply them best-effort at startup; a managed Redis
     * that forbids {@code CONFIG SET} just logs a warning and keeps its server-side policy.
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "illg.cache.vector-backend", havingValue = "redis")
    UnifiedJedis cacheJedis(@Value("${spring.data.redis.host:localhost}") String host,
                            @Value("${spring.data.redis.port:6379}") int port,
                            @Value("${illg.cache.redis-maxmemory:}") String maxMemory,
                            @Value("${illg.cache.redis-maxmemory-policy:}") String maxMemoryPolicy) {
        log.info("Cache Jedis client → {}:{}", host, port);
        JedisPooled jedis = new JedisPooled(host, port);
        applyEvictionConfig(jedis, maxMemory, maxMemoryPolicy);
        return jedis;
    }

    /** Apply {@code maxmemory}/{@code maxmemory-policy} when configured; never fatal (fail open). */
    private void applyEvictionConfig(UnifiedJedis jedis, String maxMemory, String policy) {
        try {
            if (StringUtils.hasText(maxMemory)) {
                jedis.configSet("maxmemory", maxMemory.trim());
                log.info("Redis cache maxmemory set to {}", maxMemory.trim());
            }
            if (StringUtils.hasText(policy)) {
                jedis.configSet("maxmemory-policy", policy.trim());
                log.info("Redis cache maxmemory-policy set to {}", policy.trim());
            }
        } catch (RuntimeException e) {
            log.warn("Could not apply Redis eviction config (a managed Redis may forbid CONFIG SET); "
                    + "leaving the server's existing policy in place: {}", e.toString());
        }
    }

    // ── ResponseStore (L2 body store) ─────────────────────────────────────────────
    // Tied to the SAME vector-backend switch as VectorIndex: bodies must share the vectors'
    // locality, otherwise a cross-instance vector hit finds no body and degrades to a miss.

    @Bean
    @ConditionalOnProperty(name = "illg.cache.vector-backend", havingValue = "memory", matchIfMissing = true)
    ResponseStore inMemoryResponseStore(CacheProperties props) {
        int maxSize = Math.max(props.l1().maxSize(), 10_000);
        Duration ttl = Duration.ofHours(props.l2().ttlHours());
        return new CaffeineResponseStore(maxSize, ttl);
    }

    @Bean
    @ConditionalOnProperty(name = "illg.cache.vector-backend", havingValue = "redis")
    ResponseStore redisResponseStore(UnifiedJedis cacheJedis, ObjectMapper objectMapper) {
        log.info("L2 response store: Redis (shared with the vector index)");
        return new RedisResponseStore(cacheJedis, objectMapper);
    }

    // ── Text ContentEmbedder (L2 embedder) ────────────────────────────────────────

    @Bean
    @ConditionalOnProperty(name = "illg.cache.embedder", havingValue = "hashing", matchIfMissing = true)
    ContentEmbedder hashingTextEmbedder() {
        log.info("L2 text embedder: hashing (illg.cache.embedder=hashing)");
        return new HashingTextEmbedder();
    }

    @Bean
    @ConditionalOnProperty(name = "illg.cache.embedder", havingValue = "minilm")
    ContentEmbedder miniLmTextEmbedder() throws Exception {
        log.info("L2 text embedder: all-MiniLM-L6-v2 ONNX (illg.cache.embedder=minilm) — loading model…");
        TransformersEmbeddingModel model = new TransformersEmbeddingModel();
        model.afterPropertiesSet(); // downloads (~90 MB once) + initialises ONNX runtime + tokenizer
        log.info("all-MiniLM-L6-v2 model ready");
        return new MiniLmTextEmbedder(model);
    }

    // ── HitVerifier (L2 false-positive guard) ─────────────────────────────────────

    @Bean
    @ConditionalOnProperty(name = "illg.cache.verification", havingValue = "none", matchIfMissing = true)
    HitVerifier acceptingHitVerifier() {
        log.info("L2 hit verification: none (cosine threshold only)");
        return new AcceptingHitVerifier();
    }

    @Bean
    @ConditionalOnProperty(name = "illg.cache.verification", havingValue = "lexical")
    HitVerifier lexicalHitVerifier(@Value("${illg.cache.verification-min-overlap:0.4}") double minOverlap) {
        log.info("L2 hit verification: lexical overlap (Jaccard ≥ {})", minOverlap);
        return new LexicalOverlapHitVerifier(minOverlap);
    }
}
