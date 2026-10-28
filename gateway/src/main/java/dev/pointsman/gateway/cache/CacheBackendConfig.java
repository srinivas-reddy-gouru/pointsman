package dev.pointsman.gateway.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.cache.embed.ContentEmbedder;
import dev.pointsman.gateway.cache.embed.HashingTextEmbedder;
import dev.pointsman.gateway.cache.embed.MiniLmTextEmbedder;
import dev.pointsman.gateway.cache.index.InMemoryVectorIndex;
import dev.pointsman.gateway.cache.index.RedisVectorIndex;
import dev.pointsman.gateway.cache.index.VectorIndex;
import dev.pointsman.gateway.cache.store.CaffeineResponseStore;
import dev.pointsman.gateway.cache.store.RedisResponseStore;
import dev.pointsman.gateway.cache.store.ResponseStore;
import dev.pointsman.gateway.cache.verify.AcceptingHitVerifier;
import dev.pointsman.gateway.cache.verify.HitVerifier;
import dev.pointsman.gateway.cache.verify.LexicalOverlapHitVerifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.transformers.TransformersEmbeddingModel;
import dev.pointsman.gateway.cache.embed.SessionConfiguredEmbeddingModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;

import java.time.Duration;

/**
 * Wires the two swappable L2 seams — {@link VectorIndex} and the text {@link ContentEmbedder} —
 * from configuration, so the production backends drop in without touching {@code SemanticCache}.
 *
 * <p>Two independent selectors under {@code pointsman.cache}:
 * <ul>
 *   <li>{@code vector-backend}: {@code memory} (default) → {@link InMemoryVectorIndex};
 *       {@code redis} → {@link RedisVectorIndex} over the shared Lettuce connection.</li>
 *   <li>{@code embedder}: <b>unset/{@code auto} (default) = semantic-when-possible</b> — try
 *       {@link MiniLmTextEmbedder} (real semantic embeddings, all-MiniLM-L6-v2 ONNX) and fall back to
 *       {@link HashingTextEmbedder} (lexical, false-positive-prone) if the model can't load (no
 *       network / missing artifact). The fallback is never silent: a prominent WARN plus the
 *       {@code gateway.cache.embedder.semantic} gauge (1 = MiniLM, 0 = hashing) make "am I running
 *       semantic or lexical?" a live query, not log archaeology. {@code pointsman.cache.require-semantic}
 *       (default false) turns a load failure into a hard boot failure for deployments that would
 *       rather not start than silently degrade. Explicit {@code minilm} / {@code hashing} force that
 *       choice — no auto-detect, and a forced {@code minilm} that can't load always fails the boot.</li>
 * </ul>
 *
 * <h2>MiniLM model provisioning (measured from spring-ai-transformers 1.1.0)</h2>
 * With no overrides, {@link TransformersEmbeddingModel} downloads TWO artifacts on first boot —
 * {@code model.onnx} (~90 MB) and {@code tokenizer.json} from the Spring AI GitHub repo (raw
 * githubusercontent) — into {@code ${java.io.tmpdir}/spring-ai-onnx-generative}, and reuses them from
 * there. NOTE: tmpdir is not durable (OS cleanup ⇒ re-download on a later boot). For offline /
 * deterministic deployments, bake the two files into the image and point
 * {@code pointsman.cache.minilm.model-uri} / {@code pointsman.cache.minilm.tokenizer-uri} at
 * {@code file:}/{@code classpath:} resources — local resources are used as-is, no network.
 * The two beans the defaults replace used to carry {@code @Component}; centralising creation here
 * makes the choice mutually exclusive and prevents two candidates from satisfying one injection point.
 */
@Configuration
public class CacheBackendConfig {

    /** The embedder names a bean below answers to. Anything else matches no embedder bean at all. */
    static final java.util.Set<String> EMBEDDER_SELECTIONS = java.util.Set.of("auto", "minilm", "hashing", "hosted");

    /**
     * Refuses an unknown {@code pointsman.cache.embedder} by NAME. The embedders are chosen by
     * {@code @ConditionalOnProperty}, so a typo matched none of them and startup failed later as "a bean of type
     * ContentEmbedder could not be found" after announcing a cache with no embedders - a refusal that named
     * neither the property nor the value (v1 qualification Q01.02, 24 September 2026). A post-processor, because it
     * must run BEFORE the first bean that needs an embedder is created: an ordinary guard bean lost that race on the
     * real application context (found running the release image, not by a unit test).
     */
    @Bean
    static org.springframework.beans.factory.config.BeanFactoryPostProcessor embedderSelectionGuard() {
        return beanFactory -> validateEmbedderSelection(beanFactory
                .getBean(org.springframework.core.env.Environment.class)
                .getProperty("pointsman.cache.embedder", "auto"));
    }

    static String validateEmbedderSelection(String embedder) {
        // A present-but-blank value matches NO conditional bean either (only a missing property selects auto), so it
        // is refused here too rather than failing later without a name.
        String value = embedder == null ? "" : embedder.trim();
        if (!EMBEDDER_SELECTIONS.contains(value.toLowerCase(java.util.Locale.ROOT))) {
            throw new IllegalStateException("pointsman.cache.embedder must be one of " + new java.util.TreeSet<>(EMBEDDER_SELECTIONS)
                    + " (env POINTSMAN_CACHE_EMBEDDER), was '" + embedder + "'");
        }
        return value;
    }

    private static final Logger log = LoggerFactory.getLogger(CacheBackendConfig.class);

    // ── VectorIndex (L2 vector store) ─────────────────────────────────────────────

    @Bean
    @ConditionalOnProperty(name = "pointsman.cache.vector-backend", havingValue = "memory", matchIfMissing = true)
    VectorIndex inMemoryVectorIndex() {
        log.info("L2 vector backend: in-memory (pointsman.cache.vector-backend=memory)");
        return new InMemoryVectorIndex();
    }

    @Bean
    @ConditionalOnProperty(name = "pointsman.cache.vector-backend", havingValue = "redis")
    VectorIndex redisVectorIndex(CacheRedisConnection cacheRedis,
            @Value("${pointsman.cache.redis-scan-count:500}") int scanCount) {
        log.info("L2 vector backend: Redis RediSearch (pointsman.cache.vector-backend=redis)");
        return new RedisVectorIndex(cacheRedis, scanCount);
    }

    /**
     * ONE Lettuce connection for everything the L2 cache does — vector index (FT.*, native in
     * lettuce-core 6.8+) and response bodies. Thread-safe, multiplexed, NO pool and NO checkout: the retired Jedis
     * client's default pool (8 connections, INFINITE wait) parked request virtual threads en masse
     * the moment Redis slowed, which is how the load-test soak melted the heap (docs/project/record/perf-baseline.md).
     *
     * <p>The connection carries a hard command timeout ({@code pointsman.cache.l2.op-timeout-ms},
     * default 50ms): a slow Redis costs at most the budget and the caller's fail-open catch turns it
     * into a MISS — the cache accelerates or steps aside; it never brakes. Config comes from
     * {@code pointsman.redis.cache.*}, the same node the rest of the cache tier uses (the old client
     * silently read {@code spring.data.redis.*} and pointed at the wrong Redis).
     *
     * <p>Eviction: RediSearch entries already carry per-key TTL. For overflow before TTL the right
     * lever is Redis's own {@code maxmemory} + {@code maxmemory-policy} (research consensus: TTL as
     * the default, plus LRU/LFU for memory pressure — LFU when there's a hot set, which is typical
     * for an LLM Q&A cache). When configured we apply them best-effort at startup; a managed Redis
     * that forbids {@code CONFIG SET} just logs a warning and keeps its server-side policy.
     */
    @Bean(destroyMethod = "shutdown")
    @ConditionalOnProperty(name = "pointsman.cache.vector-backend", havingValue = "redis")
    RedisClient cacheRedisClient(dev.pointsman.gateway.redis.RedisProperties redisProps) {
        dev.pointsman.gateway.redis.RedisProperties.Node node = redisProps.cache();
        // REFUSE RATHER THAN HALF-WORK. This client is a STANDALONE Lettuce client, and it is the
        // one piece of the cache endpoint that cluster mode does not yet reach: the Spring Data
        // factory built from the same node honours mode and nodes, but this reads host and port
        // only, so declaring cluster here produces a silently wrong L2 tier rather than a broken
        // one that says so.
        //
        // Two ways it goes wrong, both quiet. With `nodes` set and host/port left at their
        // defaults, this dials localhost - a Redis that is not the cluster, or nothing at all.
        // With host/port pointed at one cluster member, a standalone client MOVEDs on roughly two
        // keys in three and the semantic tier serves a third of its data while reporting misses
        // for the rest.
        //
        // A cache that looks configured and answers wrongly is worse than one that refuses, and
        // this codebase has spent a week removing exactly that shape. So it refuses, names the
        // combination, and gives the two ways out.
        if (node.isCluster()) {
            throw new IllegalStateException(
                    "pointsman.redis.cache.mode=cluster with pointsman.cache.vector-backend=redis "
                    + "is not supported yet. The L2 semantic tier uses a standalone Lettuce client "
                    + "that ignores cluster topology, so it would dial one node and MOVED on most "
                    + "keys - a cache that answers wrongly rather than one that fails. Either set "
                    + "pointsman.cache.vector-backend=memory (the L1 exact tier is unaffected and "
                    + "keeps working), or point the cache endpoint at a single Redis. The counter "
                    + "endpoint is a separate node and clusters fine - this constraint is the L2 "
                    + "semantic tier's alone.");
        }
        RedisURI.Builder uri = RedisURI.builder().withHost(node.host()).withPort(node.port());
        if (StringUtils.hasText(node.password())) {
            uri.withPassword(node.password().toCharArray());
        }
        // NOT lettucemod - that is not a dependency of this project and never has been. The
        // RediSearch commands come from NATIVE Lettuce (io.lettuce.core.search, 6.8.1). The
        // old wording cost an investigation an hour of reasoning about the wrong library.
        log.info("Cache Redis client (native Lettuce search) -> {}:{}", node.host(), node.port());
        return RedisClient.create(uri.build());
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "pointsman.cache.vector-backend", havingValue = "redis")
    CacheRedisConnection cacheRedisConnection(
            RedisClient cacheRedisClient,
            @Value("${pointsman.cache.l2.op-timeout-ms:50}") long opTimeoutMs,
            @Value("${pointsman.cache.l2.bootstrap-timeout-ms:5000}") long bootstrapTimeoutMs,
            @Value("${pointsman.cache.redis-maxmemory:}") String maxMemory,
            @Value("${pointsman.cache.redis-maxmemory-policy:}") String maxMemoryPolicy) {
        // Lazy holder: Lettuce's connect() is eager, but a dead Redis at boot must still boot the
        // gateway DEGRADED (the Jedis-era invariant). The holder connects on first use; while down,
        // ops throw into the cache's fail-open catches.
        return new CacheRedisConnection(cacheRedisClient, Duration.ofMillis(opTimeoutMs),
                maxMemory, maxMemoryPolicy, Duration.ofMillis(bootstrapTimeoutMs));
    }

    /** The Redis tier's bound: the document guard and the cache Redis store checks (see {@link L2WriteAdmission}). */
    @Bean
    @ConditionalOnProperty(name = "pointsman.cache.vector-backend", havingValue = "redis")
    L2WriteAdmission l2WriteAdmission(VectorIndex redisVectorIndex, CacheRedisConnection cacheRedis,
            io.micrometer.core.instrument.MeterRegistry meters,
            @Value("${pointsman.cache.l2.max-documents:200000}") long maxDocuments,
            @Value("${pointsman.cache.l2.size-check-ms:10000}") long sizeCheckMs,
            @Value("${pointsman.cache.l2.store-checks:report}") String storeChecks,
            @Value("${pointsman.cache.l2.size-unknown-tolerance:3}") int unknownTolerance) {
        RedisVectorIndex index = (RedisVectorIndex) redisVectorIndex;
        // An open decision expires after three missed checks: if the scheduler stops running the check, writes close.
        // The same three bound how many consecutive UNREADABLE counts are tolerated while the checks do run.
        return new L2WriteAdmission(index::documentCount,
                () -> cacheRedis.sync().configGet("maxmemory", "maxmemory-policy"),
                maxDocuments, storeChecks, meters, sizeCheckMs * 3, System::currentTimeMillis, unknownTolerance);
    }

    // ── ResponseStore (L2 body store) ─────────────────────────────────────────────
    // Tied to the SAME vector-backend switch as VectorIndex: bodies must share the vectors'
    // locality, otherwise a cross-instance vector hit finds no body and degrades to a miss.

    @Bean
    @ConditionalOnProperty(name = "pointsman.cache.vector-backend", havingValue = "memory", matchIfMissing = true)
    ResponseStore inMemoryResponseStore(CacheProperties props) {
        // The configured value stands. This store floored its size at 10,000 regardless of a
        // smaller configured L1 size, with nothing saying so - a setting accepted, confirmed on
        // the control surface, and not honoured. The floor protected nothing: the in-memory
        // vector index is bounded by TTL alone, so no size relationship between bodies and
        // vectors was being kept, and a body evicted ahead of its vector degrades that hit to a
        // miss whatever the floor. What remains, stated rather than hidden: the memory body
        // store has no size of its own and follows the L1 setting, a cross-tier coupling that
        // predates this change and is filed.
        int maxSize = props.l1().maxSize();
        Duration ttl = Duration.ofHours(props.l2().ttlHours());
        return new CaffeineResponseStore(maxSize, ttl);
    }

    @Bean
    @ConditionalOnProperty(name = "pointsman.cache.vector-backend", havingValue = "redis")
    ResponseStore redisResponseStore(CacheRedisConnection cacheRedis,
                                     ObjectMapper objectMapper,
                                     @Value("${pointsman.cache.redis-scan-count:500}") int scanCount) {
        log.info("L2 response store: Redis (shared with the vector index)");
        return new RedisResponseStore(cacheRedis, objectMapper, scanCount);
    }

    // ── Text ContentEmbedder (L2 embedder) ────────────────────────────────────────

    @Bean
    @ConditionalOnProperty(name = "pointsman.cache.embedder", havingValue = "auto", matchIfMissing = true)
    ContentEmbedder autoDetectedTextEmbedder(
            org.springframework.core.env.Environment env,
            io.micrometer.core.instrument.MeterRegistry metrics,
            @Value("${pointsman.cache.require-semantic:false}") boolean requireSemantic,
            @Value("${pointsman.cache.minilm.model-uri:}") String modelUri,
            @Value("${pointsman.cache.minilm.tokenizer-uri:}") String tokenizerUri,
            @Value("${pointsman.cache.minilm.allow-spinning:true}") boolean allowSpinning,
            @Value("${pointsman.cache.minilm.force-spinning-stop:true}") boolean forceSpinningStop,
            @Value("${pointsman.cache.minilm.intra-op-threads:0}") int intraOpThreads,
            @Value("${pointsman.cache.minilm.max-check-characters:16384}") int maxCheckCharacters,
            @Value("${pointsman.cache.minilm.max-concurrent-window-checks:2}") int maxConcurrentWindowChecks) {
        MiniLmTextEmbedder.validateWindowCheckLimits(maxCheckCharacters, maxConcurrentWindowChecks);
        SessionConfiguredEmbeddingModel.resolveIntraOpThreads(intraOpThreads);
        ContentEmbedder embedder = autoDetect(() -> loadMiniLm(modelUri, tokenizerUri, allowSpinning, forceSpinningStop, intraOpThreads, maxCheckCharacters, maxConcurrentWindowChecks), requireSemantic);
        registerSemanticGauge(metrics, embedder);
        return embedder;
    }

    @Bean
    @ConditionalOnProperty(name = "pointsman.cache.embedder", havingValue = "minilm")
    ContentEmbedder forcedMiniLmTextEmbedder(
            io.micrometer.core.instrument.MeterRegistry metrics,
            @Value("${pointsman.cache.minilm.model-uri:}") String modelUri,
            @Value("${pointsman.cache.minilm.tokenizer-uri:}") String tokenizerUri,
            @Value("${pointsman.cache.minilm.allow-spinning:true}") boolean allowSpinning,
            @Value("${pointsman.cache.minilm.force-spinning-stop:true}") boolean forceSpinningStop,
            @Value("${pointsman.cache.minilm.intra-op-threads:0}") int intraOpThreads,
            @Value("${pointsman.cache.minilm.max-check-characters:16384}") int maxCheckCharacters,
            @Value("${pointsman.cache.minilm.max-concurrent-window-checks:2}") int maxConcurrentWindowChecks) {
        MiniLmTextEmbedder.validateWindowCheckLimits(maxCheckCharacters, maxConcurrentWindowChecks);
        SessionConfiguredEmbeddingModel.resolveIntraOpThreads(intraOpThreads);
        // Explicitly chosen → no fallback: a MiniLM that can't load fails the boot with the
        // actionable message (falling back silently would resurrect the lexical false-hit default).
        ContentEmbedder embedder = loadMiniLm(modelUri, tokenizerUri, allowSpinning, forceSpinningStop, intraOpThreads, maxCheckCharacters, maxConcurrentWindowChecks);
        registerSemanticGauge(metrics, embedder);
        return embedder;
    }

    /**
     * Hosted embedding as an operator choice (fix 3): an OpenAI-compatible /v1/embeddings
     * endpoint replaces local MiniLM - how an operator buys a longer real window. Requires
     * base-url, model, and max-input-tokens (the DECLARED window this embedder reports to the
     * skip guard; no embeddings API discloses it). The API key arrives by ENVIRONMENT VARIABLE
     * NAME (api-key-env), never as a value in config - invariant #5. A failed boot probe never
     * fails the boot: the cache must not be load-bearing, so the embedder starts not-ready
     * (L2 misses, gauge 0) and re-probes lazily until the service answers.
     */
    @Bean
    @ConditionalOnProperty(name = "pointsman.cache.embedder", havingValue = "hosted")
    ContentEmbedder hostedTextEmbedder(
            io.micrometer.core.instrument.MeterRegistry metrics,
            @Value("${pointsman.cache.hosted.base-url:}") String baseUrl,
            @Value("${pointsman.cache.hosted.model:}") String model,
            @Value("${pointsman.cache.hosted.max-input-tokens:0}") int maxInputTokens,
            @Value("${pointsman.cache.hosted.api-key-env:}") String apiKeyEnv,
            @Value("${pointsman.cache.hosted.timeout-ms:2000}") int timeoutMs,
            @Value("${pointsman.cache.hosted.reprobe-ms:30000}") long reprobeMs) {
        if (!StringUtils.hasText(baseUrl) || !StringUtils.hasText(model)) {
            throw new IllegalStateException("pointsman.cache.embedder=hosted requires "
                    + "pointsman.cache.hosted.base-url and pointsman.cache.hosted.model");
        }
        String apiKey = StringUtils.hasText(apiKeyEnv) ? System.getenv(apiKeyEnv.trim()) : null;
        if (StringUtils.hasText(apiKeyEnv) && !StringUtils.hasText(apiKey)) {
            log.warn("hosted embedder: api-key-env '{}' is set but that environment variable is "
                    + "empty - requests will go out unauthenticated", apiKeyEnv.trim());
        }
        dev.pointsman.gateway.cache.embed.HostedTextEmbedder embedder =
                new dev.pointsman.gateway.cache.embed.HostedTextEmbedder(
                        baseUrl.trim(), model.trim(), maxInputTokens, apiKey, timeoutMs, reprobeMs);
        try {
            embedder.warmUp();
        } catch (RuntimeException e) {
            log.warn("hosted embedder probe failed at boot ({}): {} - starting NOT READY; the "
                    + "semantic tier misses (gauge 0) and the embedder re-probes every {}s",
                    embedder.id(), e.getMessage(), reprobeMs / 1000);
        }
        registerSemanticGauge(metrics, embedder);
        return embedder;
    }

    @Bean
    @ConditionalOnProperty(name = "pointsman.cache.embedder", havingValue = "hashing")
    ContentEmbedder hashingTextEmbedder(org.springframework.core.env.Environment env,
                                        io.micrometer.core.instrument.MeterRegistry metrics) {
        if (java.util.Arrays.stream(env.getActiveProfiles()).noneMatch("test"::equals)) {
            // The LiteLLM #18363 lesson applied to the cache: a degraded config must never be silent.
            log.warn("Semantic cache is running on the LEXICAL hashing embedder "
                    + "(pointsman.cache.embedder=hashing) — feature-hashing bag-of-words, false-positive-prone "
                    + "on lexically-similar/semantically-different prompts. Unset the property (auto) or "
                    + "set pointsman.cache.embedder=minilm for real semantic matching.");
        } else {
            log.info("L2 text embedder: hashing (pointsman.cache.embedder=hashing)");
        }
        ContentEmbedder embedder = new HashingTextEmbedder();
        registerSemanticGauge(metrics, embedder);
        return embedder;
    }

    /**
     * The auto-detect policy (default when {@code pointsman.cache.embedder} is unset): semantic when
     * possible, lexical fallback that is loud and refusable. Package-private seam so the policy is
     * unit-testable with a throwing loader — no network in the fast suite.
     */
    static ContentEmbedder autoDetect(java.util.function.Supplier<ContentEmbedder> miniLmLoader,
                                      boolean requireSemantic) {
        try {
            return miniLmLoader.get();
        } catch (RuntimeException loadFailure) {
            if (requireSemantic) {
                throw new IllegalStateException(
                        "pointsman.cache.require-semantic=true and the MiniLM ONNX model could not be loaded — "
                        + "refusing to start rather than silently degrade to the lexical embedder. "
                        + "Pre-seed the model (bake model.onnx + tokenizer.json into the image and set "
                        + "pointsman.cache.minilm.model-uri / tokenizer-uri to file:/classpath: resources) "
                        + "or fix network access to the default GitHub source.", loadFailure);
            }
            log.warn("MiniLM ONNX model could not be loaded — FALLING BACK to the LEXICAL hashing "
                    + "embedder (false-positive-prone on semantically-different prompts). The gauge "
                    + "gateway.cache.embedder.semantic is 0 for this process. Pre-seed the model for "
                    + "offline deployments (pointsman.cache.minilm.model-uri / tokenizer-uri → file:/classpath:) "
                    + "or set pointsman.cache.require-semantic=true to refuse this degradation. Cause: {}",
                    loadFailure.toString());
            return new HashingTextEmbedder();
        }
    }

    /**
     * The BAKED tokenizer artifact - the default since the 128-token wrong-answer bug. The
     * artifact Spring AI downloads by default carries {@code truncation.max_length: 128}, so two
     * long documents sharing only their opening tokenized to IDENTICAL ids, embedded to cosine
     * 1.0000, and the second was served the first's answer on live traffic. This copy is that
     * artifact with the one number corrected to the model's real 512-position window
     * (truncation itself stays - an uncapped input would crash the ONNX session). Pinned by
     * {@code MiniLmTokenizerArtifactTest} (ids) and {@code MiniLmTextEmbedderTest} (cosine).
     * Also removes the tokenizer half of the tmpdir-redownload dependency noted above.
     */
    public static final String BAKED_MINILM_TOKENIZER = "classpath:/onnx/all-MiniLM-L6-v2/tokenizer.json";

    /** Loads MiniLM; throws an actionable IllegalStateException on any failure (network, artifact, init). */
    private static ContentEmbedder loadMiniLm(String modelUri, String tokenizerUri, boolean allowSpinning,
                                             boolean forceSpinningStop, int intraOpThreads,
                                             int maxCheckCharacters, int maxConcurrentWindowChecks) {
        log.info("MiniLM window check limits: max-check-characters={}, max-concurrent-window-checks={}",
                maxCheckCharacters, maxConcurrentWindowChecks);
        log.info("L2 text embedder: all-MiniLM-L6-v2 ONNX — loading (source: {}; cache: "
                + "${java.io.tmpdir}/spring-ai-onnx-generative, ~90 MB downloaded once when remote)…",
                StringUtils.hasText(modelUri) ? modelUri : "Spring AI default (GitHub raw)");
        try {
            SessionConfiguredEmbeddingModel model = new SessionConfiguredEmbeddingModel(allowSpinning, forceSpinningStop, intraOpThreads);
            log.info("MiniLM ONNX workers: intra-op-threads={}, allow-spinning={}, force-spinning-stop={}",
                    SessionConfiguredEmbeddingModel.resolveIntraOpThreads(intraOpThreads), allowSpinning, forceSpinningStop);
            if (StringUtils.hasText(modelUri)) {
                model.setModelResource(modelUri.trim());
            }
            // The tokenizer default is the BAKED artifact, never the remote one (see the constant).
            String tokenizer = StringUtils.hasText(tokenizerUri)
                    ? tokenizerUri.trim() : BAKED_MINILM_TOKENIZER;
            model.setTokenizerResource(tokenizer);
            model.afterPropertiesSet(); // downloads (once) + initialises ONNX runtime + DJL tokenizer
            // The SAME artifact goes to the embedder for behavioural window derivation (fix 2):
            // the skip guard's number comes from the pipeline itself, never from config.
            MiniLmTextEmbedder embedder = new MiniLmTextEmbedder(model,
                    new org.springframework.core.io.DefaultResourceLoader().getResource(tokenizer),
                    maxCheckCharacters, maxConcurrentWindowChecks);
            embedder.warmUp();          // readiness probe: loaded ≠ proven — one real embed flips ready()
            log.info("all-MiniLM-L6-v2 model ready (probe passed) — semantic matching ACTIVE "
                    + "(gateway.cache.embedder.semantic=1)");
            return embedder;
        } catch (Exception e) {
            throw new IllegalStateException(
                    "MiniLM ONNX embedding model could not be loaded or failed its readiness probe "
                    + "(first boot fetches model.onnx "
                    + "~90 MB + tokenizer.json from the Spring AI GitHub repo into "
                    + "${java.io.tmpdir}/spring-ai-onnx-generative). Offline/air-gapped deployments: "
                    + "bake the artifacts into the image and set pointsman.cache.minilm.model-uri / "
                    + "tokenizer-uri to file:/classpath: resources.", e);
        }
    }

    /**
     * {@code gateway.cache.embedder.semantic}: 1 = MiniLM active <em>and warmed</em> (readiness probe
     * passed), 0 = lexical hashing or a semantic model that hasn't proven an embed yet. Reading the
     * embedder live means the gauge cannot claim semantic matching before it actually works.
     */
    static void registerSemanticGauge(io.micrometer.core.instrument.MeterRegistry metrics,
                                      ContentEmbedder embedder) {
        io.micrometer.core.instrument.Gauge
                .builder("gateway.cache.embedder.semantic",
                        () -> !(embedder instanceof HashingTextEmbedder) && embedder.ready() ? 1 : 0)
                .description("1 = a semantic embedder (MiniLM or hosted) active and warmed; "
                        + "0 = lexical hashing (false-positive-prone) or model not yet warm")
                .register(metrics);
        if (embedder instanceof dev.pointsman.gateway.cache.embed.MiniLmTextEmbedder minilm) {
            // v1 qualification gate 3 (Q03.02): the bounded window-check stage, observable while it is used.
            io.micrometer.core.instrument.Gauge.builder("gateway.cache.minilm.window_checks.active", minilm,
                            dev.pointsman.gateway.cache.embed.MiniLmTextEmbedder::windowChecksActive)
                    .description("MiniLM window checks running (bounded by pointsman.cache.minilm.max-concurrent-window-checks)")
                    .register(metrics);
            io.micrometer.core.instrument.FunctionCounter.builder("gateway.cache.minilm.window_checks.busy", minilm,
                            dev.pointsman.gateway.cache.embed.MiniLmTextEmbedder::windowChecksBusy)
                    .description("Window checks skipped because every slot was busy; the prompt bypassed the cache")
                    .register(metrics);
        }
    }

    // ── HitVerifier (L2 false-positive guard) ─────────────────────────────────────

    @Bean
    @ConditionalOnProperty(name = "pointsman.cache.verification", havingValue = "none")
    HitVerifier acceptingHitVerifier() {
        log.info("L2 hit verification: none (cosine threshold only) - EXPLICITLY chosen; the "
                + "default is lexical");
        return new AcceptingHitVerifier();
    }

    /**
     * DEFAULT since fix 2 of the 128-token bug (previously opt-in): the docs prescribed pairing
     * lexical verification with the risky context modes and nothing enforced it - a filed
     * finding; this is where it stops being advice. Below the embedder's window two prompts can
     * still share enough text to clear cosine while asking different questions. Trade-offs,
     * stated: some genuine paraphrase hits with low lexical overlap are now rejected (recall
     * traded for correctness), and new entries store their query text in index metadata so the
     * verifier has something to compare - comparable exposure to the response bodies the store
     * already holds. Opt out explicitly with {@code pointsman.cache.verification=none}.
     */
    @Bean
    @ConditionalOnProperty(name = "pointsman.cache.verification", havingValue = "lexical", matchIfMissing = true)
    HitVerifier lexicalHitVerifier(@Value("${pointsman.cache.verification-min-overlap:0.4}") double minOverlap) {
        log.info("L2 hit verification: lexical overlap (Jaccard >= {}) - the default", minOverlap);
        return new LexicalOverlapHitVerifier(minOverlap);
    }
}
