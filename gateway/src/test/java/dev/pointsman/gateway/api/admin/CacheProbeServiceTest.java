package dev.pointsman.gateway.api.admin;

import dev.pointsman.gateway.cache.CacheProperties;
import dev.pointsman.gateway.cache.CacheThresholds;
import dev.pointsman.gateway.cache.Modality;
import dev.pointsman.gateway.cache.SemanticCache;
import dev.pointsman.gateway.cache.content.ContentPart;
import dev.pointsman.gateway.cache.embed.ContentEmbedder;
import dev.pointsman.gateway.cache.index.InMemoryVectorIndex;
import dev.pointsman.gateway.cache.store.CaffeineResponseStore;
import dev.pointsman.gateway.cache.verify.AcceptingHitVerifier;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link CacheProbeService}'s gates: the live read path's own order and vocabulary
 * (skipped-short → unready → skipped-window → consulted), each verdict naming WHICH text fired
 * it, and every number after a fired gate {@code null} rather than invented. Plus the
 * disabled-cache honesty: the probe still answers (tuning happens before enabling) while
 * {@code cache_enabled} says the live path would not.
 */
class CacheProbeServiceTest {

    /** Constant unit vector (cosine always 1.0); window caps at 60 chars; readiness switchable. */
    static final class GatedEmbedder implements ContentEmbedder {
        final boolean ready;
        GatedEmbedder(boolean ready) { this.ready = ready; }
        @Override public float[] embed(ContentPart part) { return new float[]{1f, 0f, 0f}; }
        @Override public int dimension() { return 3; }
        @Override public String namespace() { return "text"; }
        @Override public Modality modality() { return Modality.TEXT; }
        @Override public String id() { return "gated-test-v1"; }
        @Override public boolean ready() { return ready; }
        @Override public int maxInputTokens() { return 60; }
        @Override public boolean fits(ContentPart part) {
            return ((ContentPart.TextPart) part).text().length() <= 60;
        }
    }

    private static final String OK_A = "a text comfortably past the minimum length gate";
    private static final String OK_B = "b text comfortably past the minimum length gate";

    private CacheProbeService service(boolean enabled, boolean embedderReady) {
        CacheProperties props = props(enabled);
        SemanticCache l2 = new SemanticCache(List.of(new GatedEmbedder(embedderReady)),
                new InMemoryVectorIndex(), new CaffeineResponseStore(100, Duration.ofHours(1)),
                new AcceptingHitVerifier(),
                new CacheThresholds(new org.springframework.mock.env.MockEnvironment(), props),
                true, props);
        return new CacheProbeService(props, l2);
    }

    @Test
    void gatesFireInTheLivePathsOrderAndNameTheText() {
        CacheProbeService service = service(true, true);

        var shortA = service.probe("tiny", OK_B).semantic();
        assertThat(shortA.outcome()).isEqualTo("skipped-short");
        assertThat(shortA.gatedText()).isEqualTo("a");
        assertThat(shortA.similarity()).as("no number is invented past a fired gate").isNull();
        assertThat(shortA.wouldHit()).isNull();

        var shortB = service.probe(OK_A, "tiny").semantic();
        assertThat(shortB.outcome()).isEqualTo("skipped-short");
        assertThat(shortB.gatedText()).isEqualTo("b");

        String over = "x".repeat(61) + " padding well past the embedder window cap";
        var windowA = service.probe(over, OK_B).semantic();
        assertThat(windowA.outcome()).isEqualTo("skipped-window");
        assertThat(windowA.gatedText()).isEqualTo("a");

        var windowB = service.probe(OK_A, over).semantic();
        assertThat(windowB.outcome()).isEqualTo("skipped-window");
        assertThat(windowB.gatedText()).isEqualTo("b");
    }

    @Test
    void warmingEmbedderReadsUnreadyNotAVerdict() {
        var semantic = service(true, false).probe(OK_A, OK_B).semantic();
        assertThat(semantic.outcome()).isEqualTo("unready");
        assertThat(semantic.gatedText()).isNull();
        assertThat(semantic.similarity()).isNull();
        assertThat(semantic.wouldHit()).isNull();
    }

    @Test
    void consultedCarriesTheNumbersAndTheComposedVerdict() {
        var res = service(true, true).probe(OK_A, OK_B);
        assertThat(res.identical()).isFalse();
        assertThat(res.semantic().outcome()).isEqualTo("consulted");
        assertThat(res.semantic().similarity()).isEqualTo(1.0);
        assertThat(res.semantic().clearsThreshold()).isTrue();
        assertThat(res.semantic().verifierAccepts()).isTrue();
        assertThat(res.semantic().wouldHit()).isTrue();
        assertThat(res.threshold()).isEqualTo(0.92);
        assertThat(res.verification()).isEqualTo("none");
    }

    @Test
    void disabledCacheStillAnswersButSaysSo() {
        var res = service(false, true).probe(OK_A, OK_B);
        assertThat(res.cacheEnabled()).isFalse();
        assertThat(res.semantic().outcome())
                .as("tuning happens before enabling - the probe must not go dark with the cache")
                .isEqualTo("consulted");
        assertThat(res.semantic().similarity()).isEqualTo(1.0);
    }

    private static CacheProperties props(boolean enabled) {
        return new CacheProperties(enabled, "exact", "v1", 20, false,
                new CacheProperties.L1(10_000, 15),
                new CacheProperties.L2(24, 0.85),
                Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, "gated-test-v1", false)),
                Map.of());
    }
}
