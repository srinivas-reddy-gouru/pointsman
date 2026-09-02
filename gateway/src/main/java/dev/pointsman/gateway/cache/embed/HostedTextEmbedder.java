package dev.pointsman.gateway.cache.embed;

import dev.pointsman.gateway.cache.Modality;
import dev.pointsman.gateway.cache.content.ContentPart;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Hosted embedding as an operator choice ({@code pointsman.cache.embedder=hosted}): an
 * OpenAI-compatible {@code POST /v1/embeddings} endpoint replaces the local MiniLM, which is how
 * an operator buys a longer real window (LiteLLM's and Bifrost's approach). Local MiniLM stays
 * the default and needs no configuration.
 *
 * <p><b>The window still comes from this embedder.</b> No embeddings API discloses its context
 * window, so the operator DECLARES {@code max-input-tokens} when selecting the provider - a
 * required, deliberate part of choosing hosted - and this class reports it through
 * {@link #maxInputTokens()} so the skip guard moves automatically. The guard itself never holds
 * a number of its own. {@link #fits} estimates tokens by the gateway's standing chars/4
 * heuristic (the provider's tokenizer is unknown here); an under-estimate that slips an
 * over-window text through meets the provider's own 4xx and fails open to a miss.
 *
 * <p><b>Network on the request path, so: timeout + fail-open.</b> One {@code timeout-ms} bounds
 * connect and read (the {@code CacheContextClient} posture, same default); any error or timeout
 * throws into the cache's existing fail-open machinery - the request proceeds without the
 * semantic tier, and repeated failures OPEN the L2 breaker so a dead embedding service costs
 * ~zero per request. The cache is an optimisation and never load-bearing, which is also why a
 * failed boot probe does NOT fail the boot: the embedder starts not-ready (L2 misses, gauge 0)
 * and re-probes lazily at most every 30s until the service answers.
 *
 * <p><b>No vector-space mixing.</b> {@link #id()} carries the endpoint model,
 * {@link #dimension()} is derived from the first successful probe, and both join the embedder
 * fingerprint with the declared window - switching to, from, or between hosted models
 * repartitions the L2 scope and old entries age out by TTL.
 */
public class HostedTextEmbedder implements ContentEmbedder {

    private static final Logger log = LoggerFactory.getLogger(HostedTextEmbedder.class);

    /** Chars-per-token estimate - the same heuristic RequestProfile uses gateway-wide. */
    private static final int CHARS_PER_TOKEN = 4;

    /** Shipped reprobe interval ({@code pointsman.cache.hosted.reprobe-ms}, lifted 2026-09-02). */
    static final long REPROBE_INTERVAL_MS = 30_000;
    private final long reprobeIntervalMs;

    private final RestClient client;
    private final String model;
    private final int maxInputTokens;
    private final String apiKey;

    private final AtomicBoolean ready = new AtomicBoolean(false);
    private final AtomicLong lastProbeAt = new AtomicLong(0);
    private volatile int dimension = -1;

    public HostedTextEmbedder(String baseUrl, String model, int maxInputTokens,
                              String apiKey, int timeoutMs) {
        this(baseUrl, model, maxInputTokens, apiKey, timeoutMs, REPROBE_INTERVAL_MS);
    }

    public HostedTextEmbedder(String baseUrl, String model, int maxInputTokens,
                              String apiKey, int timeoutMs, long reprobeIntervalMs) {
        if (reprobeIntervalMs < 1) {
            throw new IllegalStateException("pointsman.cache.hosted.reprobe-ms must be positive, was " + reprobeIntervalMs);
        }
        this.reprobeIntervalMs = reprobeIntervalMs;
        if (maxInputTokens <= 0) {
            throw new IllegalStateException("pointsman.cache.hosted.max-input-tokens is required "
                    + "and must be positive: no embeddings API discloses its window, so choosing "
                    + "hosted means declaring the provider's real input limit - the skip guard "
                    + "reads it from this embedder (never from its own config)");
        }
        this.model = model;
        this.maxInputTokens = maxInputTokens;
        this.apiKey = apiKey;
        SimpleClientHttpRequestFactory rf = new SimpleClientHttpRequestFactory();
        rf.setConnectTimeout(Duration.ofMillis(timeoutMs));
        rf.setReadTimeout(Duration.ofMillis(timeoutMs));
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(rf).build();
    }

    /** The wire call. Throws on any transport/HTTP/shape error - the caller fails open. */
    public long reprobeIntervalMs() {
        return reprobeIntervalMs;
    }

    private float[] embedRemote(String text) {
        var spec = client.post().uri("/v1/embeddings");
        if (apiKey != null && !apiKey.isBlank()) {
            spec = spec.header("Authorization", "Bearer " + apiKey);
        }
        Map<?, ?> body = spec
                .header("Content-Type", "application/json")
                .body(Map.of("model", model, "input", List.of(text)))
                .retrieve()
                .body(Map.class);
        if (body == null || !(body.get("data") instanceof List<?> data) || data.isEmpty()
                || !(data.get(0) instanceof Map<?, ?> first)
                || !(first.get("embedding") instanceof List<?> raw) || raw.isEmpty()) {
            throw new IllegalStateException("hosted embeddings response missing data[0].embedding");
        }
        float[] v = new float[raw.size()];
        for (int i = 0; i < raw.size(); i++) {
            v[i] = ((Number) raw.get(i)).floatValue();
        }
        l2normalise(v);
        return v;
    }

    @Override
    public float[] embed(ContentPart part) {
        if (!(part instanceof ContentPart.TextPart(String text))) {
            throw new IllegalArgumentException("HostedTextEmbedder cannot embed " + part.modality());
        }
        return embedRemote(text);
    }

    /** Derived from the first successful probe; -1 until then (not-ready gates all use). */
    @Override
    public int dimension() {
        return dimension;
    }

    @Override public String namespace()  { return "text"; }
    @Override public Modality modality() { return Modality.TEXT; }
    @Override public String id()         { return "hosted-" + model; }

    @Override
    public int maxInputTokens() {
        return maxInputTokens;
    }

    @Override
    public boolean fits(ContentPart part) {
        return part instanceof ContentPart.TextPart(String text)
                && (text.length() / CHARS_PER_TOKEN) <= maxInputTokens;
    }

    /**
     * Ready after one PROVEN embed. A boot-time probe failure leaves the embedder not-ready
     * (L2 misses; never a boot failure - the network is expected to flake and the cache must
     * never be load-bearing) and this re-probes lazily, at most every {@code pointsman.cache.hosted.reprobe-ms} (30s shipped),
     * so a service that comes up later heals without a restart - the wedged-breaker lesson.
     */
    @Override
    public boolean ready() {
        if (ready.get()) {
            return true;
        }
        long now = System.currentTimeMillis();
        long last = lastProbeAt.get();
        if (now - last >= reprobeIntervalMs && lastProbeAt.compareAndSet(last, now)) {
            try {
                warmUp();
            } catch (RuntimeException e) {
                log.warn("hosted embedder still not ready ({}): {} - semantic tier misses until "
                        + "it answers; retrying in {}s", id(), e.getMessage(), reprobeIntervalMs / 1000);
            }
        }
        return ready.get();
    }

    /** One real embed proves the endpoint and derives the dimension. Throws on failure. */
    public void warmUp() {
        float[] v = embedRemote("readiness probe: the quick brown fox");
        if (v.length == 0) {
            throw new IllegalStateException("hosted embeddings probe returned an empty vector");
        }
        this.dimension = v.length;
        ready.set(true);
        log.info("hosted embedder ready: {} dim={} window={} tokens", id(), dimension, maxInputTokens);
    }

    private static void l2normalise(float[] v) {
        double sum = 0.0;
        for (float x : v) {
            sum += (double) x * x;
        }
        if (sum == 0.0) {
            return;
        }
        float inv = (float) (1.0 / Math.sqrt(sum));
        for (int i = 0; i < v.length; i++) {
            v[i] *= inv;
        }
    }
}
