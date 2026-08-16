package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/**
 * The cache's observability tap, called synchronously on <b>every</b> hit (nanoseconds: one tagged
 * metric + one dice roll) from {@code CacheService}:
 * <ul>
 *   <li><b>Metric, every hit:</b> a {@code gateway.cache.hit.similarity} distribution summary tagged
 *       by {@code modality} and {@code hit_type}, so the similarity distribution — the early-warning
 *       signal for a drifting threshold — is visible in Prometheus without touching the DB.</li>
 *   <li><b>Durable sample, a configurable fraction:</b> {@code pointsman.cache.debug-sample-rate} of hits
 *       (default 2%) are written to {@code cache_hit_samples} via the async fail-safe
 *       {@link CacheHitSampleRecorder}, giving an offline grader the raw material to compute a
 *       false-positive rate. Semantic-cache failures are silent (a bad hit is a confident 200) and
 *       hit RATE looks best exactly when false positives are high — sampling + grading is the only
 *       defense the literature agrees on.</li>
 * </ul>
 *
 * <p><b>Content-free by default:</b> prompt/response text is recorded only while
 * {@code pointsman.cache.debug-sample-content} is explicitly on (a debugging window) — scores, ids, and
 * metadata are enough for threshold analysis, and the sample table must never become a PII store.
 * Everything here is best-effort: a failure is the recorder's to swallow, never the served hit's.
 */
@Component
public class CacheHitSampler {

    private final double sampleRate;
    private final boolean sampleContent;
    private final CacheHitSampleRecorder recorder;
    private final CacheThresholds thresholds;
    private final MeterRegistry metrics;
    private final DoubleSupplier random;

    @Autowired
    public CacheHitSampler(@Value("${pointsman.cache.debug-sample-rate:0.02}") double sampleRate,
                           @Value("${pointsman.cache.debug-sample-content:false}") boolean sampleContent,
                           CacheHitSampleRecorder recorder,
                           CacheThresholds thresholds,
                           MeterRegistry metrics) {
        this(sampleRate, sampleContent, recorder, thresholds, metrics,
                () -> ThreadLocalRandom.current().nextDouble());
    }

    /** Test seam: an injectable random source so sampling decisions are deterministic in tests. */
    CacheHitSampler(double sampleRate, boolean sampleContent, CacheHitSampleRecorder recorder,
                    CacheThresholds thresholds, MeterRegistry metrics, DoubleSupplier random) {
        this.sampleRate = sampleRate;
        this.sampleContent = sampleContent;
        this.recorder = recorder;
        this.thresholds = thresholds;
        this.metrics = metrics;
        this.random = random;
    }

    /** A never-sampling instance for tests that construct {@code CacheService} directly. */
    public static CacheHitSampler disabled() {
        return new CacheHitSampler(0.0, false, null, null, new SimpleMeterRegistry(), () -> 1.0);
    }

    /**
     * Called on every served cache hit. {@code cacheId} locates the entry: the L1 composite key for
     * exact hits, the answer-contract scope for semantic hits.
     */
    public void onHit(ChatCompletionRequest request, String tenantId, CacheResult result, String cacheId) {
        boolean semantic = "HIT-L2".equals(result.source());
        String hitType = semantic ? "semantic" : "exact";
        String modality = result.modality() != null ? result.modality().name().toLowerCase() : "text";

        metrics.summary("gateway.cache.hit.similarity", "modality", modality, "hit_type", hitType)
                .record(result.similarity());

        if (random.getAsDouble() >= sampleRate) {
            return;   // not sampled — the common case costs one dice roll
        }
        try {
            metrics.counter("gateway.cache.hit.samples", "hit_type", hitType).increment();
            Double threshold = semantic && result.modality() != null
                    ? thresholds.thresholdFor(result.modality()) : null;
            recorder.record(new CacheHitSample(
                    tenantId,
                    semantic && result.modality() != null ? result.modality().name().toLowerCase() : null,
                    cacheId,
                    result.similarity(),
                    threshold,
                    hitType,
                    request.model(),
                    sampleContent ? lastUserMessage(request) : null,
                    sampleContent ? firstChoiceContent(result) : null));
        } catch (RuntimeException e) {
            // Best-effort by contract: a sampling failure (e.g. a saturated async queue rejecting the
            // hand-off) must never affect the served hit it is observing.
            org.slf4j.LoggerFactory.getLogger(CacheHitSampler.class)
                    .warn("Cache-hit sampling failed (non-fatal): {}", e.getMessage());
        }
    }

    private static String lastUserMessage(ChatCompletionRequest request) {
        List<ChatMessage> messages = request.messages();
        if (messages == null || messages.isEmpty()) {
            return null;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            if ("user".equals(messages.get(i).role())) {
                return messages.get(i).content();
            }
        }
        return null;
    }

    private static String firstChoiceContent(CacheResult result) {
        var response = result.response();
        if (response == null || response.choices() == null || response.choices().isEmpty()
                || response.choices().get(0).message() == null) {
            return null;
        }
        return response.choices().get(0).message().content();
    }
}
