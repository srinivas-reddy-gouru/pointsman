package dev.pointsman.gateway.cache.benchmark;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.cache.CacheProperties;
import dev.pointsman.gateway.cache.CacheResult;
import dev.pointsman.gateway.cache.CacheService;
import dev.pointsman.gateway.cache.CacheThresholds;
import dev.pointsman.gateway.cache.ExactMatchCache;
import dev.pointsman.gateway.cache.SemanticCache;
import dev.pointsman.gateway.cache.content.ContentExtractor;
import dev.pointsman.gateway.cache.embed.ContentEmbedder;
import dev.pointsman.gateway.cache.embed.HashingTextEmbedder;
import dev.pointsman.gateway.cache.embed.MiniLmTextEmbedder;
import dev.pointsman.gateway.cache.fingerprint.Fingerprinter;
import dev.pointsman.gateway.cache.fingerprint.TextFingerprinter;
import dev.pointsman.gateway.cache.index.InMemoryVectorIndex;
import dev.pointsman.gateway.cache.store.CaffeineResponseStore;
import dev.pointsman.gateway.cache.verify.AcceptingHitVerifier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import dev.pointsman.gateway.cache.embed.SessionConfiguredEmbeddingModel;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The M1 acceptance benchmark: replay a fixed {@link ReplayCorpus} through the cache and assert the
 * hit rate clears the 30% bar — <em>and</em> that every hit returned the right answer (precision
 * 1.0), so the rate can't be inflated by loosening the threshold into false positives.
 *
 * <p>The default run uses the dependency-free {@link HashingTextEmbedder}, so it gates ≥30% in CI
 * with no model download and no flakiness (the corpus's repetition is exact + normalisation-variant).
 * A second run, gated behind {@code -Dpointsman.test.minilm=true}, certifies the same on the production
 * MiniLM embedder.
 */
class CacheReplayBenchmarkTest {

    private static final CacheService.CacheControl DEFAULT = CacheService.CacheControl.DEFAULT;
    private static final String TENANT = "_bench";

    @Test
    void hashingCacheClearsThirtyPercentWithFullPrecision() {
        Result r = replay(newService(new HashingTextEmbedder()), ReplayCorpus.standard());
        report("hashing", r);

        assertThat(r.hitRate()).isGreaterThanOrEqualTo(0.30); // M1 bar
        assertThat(r.precision()).isEqualTo(1.0);             // no wrong answers served
    }

    @Test
    @EnabledIfSystemProperty(named = "pointsman.test.minilm", matches = "true")
    void minilmCacheClearsThirtyPercentWithFullPrecision() throws Exception {
        Result r = replay(newService(miniLm()), ReplayCorpus.standard());
        report("minilm", r);

        assertThat(r.hitRate()).isGreaterThanOrEqualTo(0.30);
        assertThat(r.precision()).isEqualTo(1.0);
    }

    /**
     * Measure the hit rate on an <em>external</em> corpus — a client's own exported traffic — via
     * {@code -Dpointsman.benchmark.corpus=/path/to/traffic.txt} (optionally {@code -Dpointsman.test.minilm=true}
     * for the production embedder). Reports the number; there is no 30% gate, because the real hit
     * rate is whatever the workload happens to be. Precision is shown only if the corpus is labeled.
     */
    @Test
    @EnabledIfSystemProperty(named = "pointsman.benchmark.corpus", matches = ".+")
    void measureExternalCorpus() throws Exception {
        List<ReplayCorpus.Entry> corpus = ReplayCorpus.fromFile(Path.of(System.getProperty("pointsman.benchmark.corpus")));
        assertThat(corpus).as("external corpus must not be empty").isNotEmpty();

        boolean minilm = Boolean.getBoolean("pointsman.test.minilm");
        Result r = replay(newService(minilm ? miniLm() : new HashingTextEmbedder()), corpus);
        report(minilm ? "minilm" : "hashing", r);
    }

    private static MiniLmTextEmbedder miniLm() throws Exception {
        SessionConfiguredEmbeddingModel model = new SessionConfiguredEmbeddingModel(false);
        model.setTokenizerResource(dev.pointsman.gateway.cache.CacheBackendConfig.BAKED_MINILM_TOKENIZER);
        model.afterPropertiesSet();
        MiniLmTextEmbedder embedder = new MiniLmTextEmbedder(model);
        embedder.warmUp(); // match production readiness; an unready embedder never exercises L2
        assertThat(embedder.ready()).as("the benchmark must exercise the semantic tier").isTrue();
        return embedder;
    }

    // ── harness ──────────────────────────────────────────────────────────────────

    /** Aggregate replay outcome. {@code falsePositive} = a hit that served a different topic's answer. */
    private record Result(int total, int l1, int l2, int miss, int falsePositive, boolean labeled) {
        int hits()         { return l1 + l2; }
        double hitRate()   { return total == 0 ? 0.0 : hits() / (double) total; }
        double precision() { return hits() == 0 ? 1.0 : (hits() - falsePositive) / (double) hits(); }
    }

    private static Result replay(CacheService svc, List<ReplayCorpus.Entry> corpus) {
        boolean labeled = ReplayCorpus.isLabeled(corpus);
        int l1 = 0, l2 = 0, miss = 0, fp = 0, uid = 0;
        for (ReplayCorpus.Entry e : corpus) {
            ChatCompletionRequest req = request(e.text());
            CacheResult result = svc.lookup(req, TENANT, DEFAULT);
            if (result.hit()) {
                if (labeled && !answerContent(e.topicId()).equals(served(result))) {
                    fp++; // a hit, but it returned some other topic's answer → false positive
                }
                if ("HIT-L1".equals(result.source())) {
                    l1++;
                } else {
                    l2++;
                }
            } else {
                miss++;
                // simulate the provider + populate; unlabeled entries get a unique synthetic id
                String id = e.topicId() != null ? e.topicId() : "u" + (uid++);
                svc.store(req, answer(id), TENANT, DEFAULT);
            }
        }
        return new Result(corpus.size(), l1, l2, miss, fp, labeled);
    }

    private static void report(String embedder, Result r) {
        String precision = r.labeled() ? String.format(Locale.ROOT, "%.1f%%", r.precision() * 100) : "n/a (unlabeled)";
        System.out.printf(Locale.ROOT,
                "%n[cache-benchmark] embedder=%-7s  hit-rate=%.1f%%  (L1=%d  L2=%d  miss=%d  total=%d)  precision=%s%n",
                embedder, r.hitRate() * 100, r.l1(), r.l2(), r.miss(), r.total(), precision);
    }

    // ── fixtures ─────────────────────────────────────────────────────────────────

    private static CacheService newService(ContentEmbedder embedder) {
        CacheProperties props = props();
        ContentExtractor extractor = new ContentExtractor();
        List<Fingerprinter> fps = List.of(new TextFingerprinter());
        ExactMatchCache l1 = new ExactMatchCache(props, true);
        CaffeineResponseStore store = new CaffeineResponseStore(10_000, Duration.ofHours(24));
        CacheThresholds thresholds = new CacheThresholds(new MockEnvironment(), props);
        SemanticCache l2 = new SemanticCache(List.of(embedder), new InMemoryVectorIndex(),
                store, new AcceptingHitVerifier(), thresholds, true, props);
        dev.pointsman.gateway.cache.TemperatureCachePolicy tempPolicy =
                new dev.pointsman.gateway.cache.TemperatureCachePolicy(new MockEnvironment(), props);
        dev.pointsman.gateway.cache.ContextResolver contextResolver = new dev.pointsman.gateway.cache.ContextResolver(
                extractor, new dev.pointsman.gateway.cache.ContextCachePolicy(new MockEnvironment()),
                new dev.pointsman.gateway.cache.CacheContextClient(new dev.pointsman.gateway.config.PolicyServiceEndpoint("http://localhost:0"), 50), new SimpleMeterRegistry());
        return new CacheService(props, extractor, fps, l1, l2,
                new dev.pointsman.gateway.cache.SingleFlight(60_000), tempPolicy, contextResolver,
                new SimpleMeterRegistry(), dev.pointsman.gateway.cache.CacheHitSampler.disabled(),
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

    /** temperature 0 on purpose (ruling R4, September 2026 review): the corpus measures the
     *  semantic tier, which the default mode consults for deterministic requests only; a corpus
     *  that named no temperature would now measure the exact tier alone and clear nothing. */
    private static ChatCompletionRequest request(String text) {
        return new ChatCompletionRequest("gpt-4o-mini", List.of(new ChatMessage("user", text)), 256, 0.0, false);
    }

    private static String answerContent(String topicId) {
        return "ANSWER_FOR:" + topicId;
    }

    private static ChatCompletionResponse answer(String topicId) {
        return new ChatCompletionResponse("chatcmpl-" + topicId, "chat.completion", 1L, "gpt-4o-mini",
                List.of(new ChatChoice(0, new ChatMessage("assistant", answerContent(topicId)), "stop")),
                new Usage(20, 30, 50));
    }

    private static String served(CacheResult r) {
        return r.response().choices().get(0).message().content();
    }
}
