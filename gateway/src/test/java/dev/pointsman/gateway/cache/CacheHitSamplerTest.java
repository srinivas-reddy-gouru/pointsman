package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link CacheHitSampler} semantics on a deterministic random seam: sampling honors the configured
 * rate, rows are CONTENT-FREE unless the content flag is on, the similarity metric records on every
 * hit regardless of sampling, and a recorder failure never propagates to the served hit.
 */
class CacheHitSamplerTest {

    private final CacheHitSampleRecorder recorder = mock(CacheHitSampleRecorder.class);
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();

    private CacheThresholds thresholds() {
        CacheProperties props = new CacheProperties(true, "exact", "v1", 20, false,
                new CacheProperties.L1(10_000, 15),
                new CacheProperties.L2(24, 0.85),
                Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, "hashing-text-v1", false)),
                Map.of());
        return new CacheThresholds(new MockEnvironment(), props);
    }

    private CacheHitSampler sampler(double rate, boolean content, double nextRandom) {
        return new CacheHitSampler(rate, content, recorder, thresholds(), metrics, () -> nextRandom);
    }

    private static ChatCompletionRequest request() {
        return new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", "what is the capital of France", null)),
                null, null, false);
    }

    private static CacheResult semanticHit() {
        ChatCompletionResponse resp = new ChatCompletionResponse("c1", "chat.completion", 0L, "gpt-4o-mini",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "Paris", null), "stop")), null);
        return CacheResult.l2(Modality.TEXT, 0.95, resp);
    }

    @Test
    void sampledSemanticHitRecordsScoresAndMetadataButNoContentByDefault() {
        sampler(0.02, false, 0.01).onHit(request(), "org-1", semanticHit(), "scope-abc");   // 0.01 < 0.02 → sampled

        ArgumentCaptor<CacheHitSample> captor = ArgumentCaptor.forClass(CacheHitSample.class);
        verify(recorder).record(captor.capture());
        CacheHitSample s = captor.getValue();
        assertThat(s.getTenantId()).isEqualTo("org-1");
        assertThat(s.getHitType()).isEqualTo("semantic");
        assertThat(s.getModality()).isEqualTo("text");
        assertThat(s.getCacheId()).isEqualTo("scope-abc");
        assertThat(s.getSimilarity()).isEqualTo(0.95);
        assertThat(s.getThresholdAtHit()).isEqualTo(0.92);
        assertThat(s.getModel()).isEqualTo("gpt-4o-mini");
        assertThat(s.getPrompt()).as("content-free by default").isNull();
        assertThat(s.getResponse()).as("content-free by default").isNull();
    }

    @Test
    void contentIsRecordedOnlyUnderTheExplicitFlag() {
        sampler(1.0, true, 0.0).onHit(request(), "org-1", semanticHit(), "scope-abc");

        ArgumentCaptor<CacheHitSample> captor = ArgumentCaptor.forClass(CacheHitSample.class);
        verify(recorder).record(captor.capture());
        assertThat(captor.getValue().getPrompt()).isEqualTo("what is the capital of France");
        assertThat(captor.getValue().getResponse()).isEqualTo("Paris");
    }

    @Test
    void aHitAboveTheSampleRateRecordsNothingButStillRecordsTheMetric() {
        sampler(0.02, false, 0.5).onHit(request(), "org-1", semanticHit(), "scope-abc");   // 0.5 ≥ 0.02 → skip

        verify(recorder, never()).record(any());
        // The similarity distribution records on EVERY hit — it is the DB-free drift signal.
        assertThat(metrics.summary("gateway.cache.hit.similarity",
                "modality", "text", "hit_type", "semantic").count()).isEqualTo(1);
    }

    @Test
    void exactHitsCarryNoThresholdAndTagAsExact() {
        ChatCompletionResponse resp = new ChatCompletionResponse("c1", "chat.completion", 0L, "gpt-4o-mini",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "Paris", null), "stop")), null);
        sampler(1.0, false, 0.0).onHit(request(), "org-1", CacheResult.l1(resp), "l1-key");

        ArgumentCaptor<CacheHitSample> captor = ArgumentCaptor.forClass(CacheHitSample.class);
        verify(recorder).record(captor.capture());
        assertThat(captor.getValue().getHitType()).isEqualTo("exact");
        assertThat(captor.getValue().getSimilarity()).isEqualTo(1.0);
        assertThat(captor.getValue().getThresholdAtHit()).isNull();
        assertThat(captor.getValue().getCacheId()).isEqualTo("l1-key");
    }

    @Test
    void aThrowingRecorderNeverBreaksTheServedHit() {
        doThrow(new RuntimeException("db down")).when(recorder).record(any());

        assertThatCode(() -> sampler(1.0, false, 0.0).onHit(request(), "org-1", semanticHit(), "s"))
                .doesNotThrowAnyException();
    }
}
