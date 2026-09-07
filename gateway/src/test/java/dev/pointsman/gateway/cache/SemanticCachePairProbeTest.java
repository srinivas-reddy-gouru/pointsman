package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.cache.content.ContentPart;
import dev.pointsman.gateway.cache.embed.ContentEmbedder;
import dev.pointsman.gateway.cache.index.InMemoryVectorIndex;
import dev.pointsman.gateway.cache.store.CaffeineResponseStore;
import dev.pointsman.gateway.cache.verify.AcceptingHitVerifier;
import dev.pointsman.gateway.cache.verify.HitVerifier;
import dev.pointsman.gateway.cache.verify.LexicalOverlapHitVerifier;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * {@link SemanticCache#probePair}: the pair-probe's arithmetic and its two contracts — the cosine
 * is the real dot product of the live embedder's vectors, and the ACTIVE verifier judges the pair
 * exactly as it would judge a live candidate (text b's content under {@code "q"} precisely when
 * the verifier requires stored query text — the lexical rejection below is the proof the metadata
 * wiring is real, because without {@code "q"} that verifier accepts blindly). Plus M-PROBE-READ-ONLY:
 * a probe writes nothing a later lookup could find.
 */
class SemanticCachePairProbeTest {

    /** Direction-per-keyword embedder → controlled cosines: east ⟂ north, northeast between. */
    static final class CompassEmbedder implements ContentEmbedder {
        @Override public float[] embed(ContentPart part) {
            String text = ((ContentPart.TextPart) part).text();
            if (text.contains("northeast")) {
                return new float[]{0.70710678f, 0.70710678f, 0f};
            }
            if (text.contains("north")) {
                return new float[]{0f, 1f, 0f};
            }
            return new float[]{1f, 0f, 0f};
        }
        @Override public int dimension() { return 3; }
        @Override public String namespace() { return "text"; }
        @Override public Modality modality() { return Modality.TEXT; }
        @Override public String id() { return "compass-test-v1"; }
    }

    private SemanticCache cache(HitVerifier verifier) {
        CacheProperties props = props();
        return new SemanticCache(List.of(new CompassEmbedder()), new InMemoryVectorIndex(),
                new CaffeineResponseStore(100, Duration.ofHours(1)), verifier,
                new CacheThresholds(new org.springframework.mock.env.MockEnvironment(), props), true, props);
    }

    @Test
    void similarityIsTheRealDotProduct() {
        SemanticCache cache = cache(new AcceptingHitVerifier());
        var probe = cache.probePair(part("sailing east today"), part("sailing northeast today"));
        assertThat(probe.similarity()).isCloseTo(0.70710678, within(1e-6));

        assertThat(cache.probePair(part("going east"), part("going north")).similarity())
                .isCloseTo(0.0, within(1e-6));
        assertThat(cache.probePair(part("going east"), part("going east")).similarity())
                .isCloseTo(1.0, within(1e-6));
    }

    @Test
    void lexicalVerifierJudgesThePairAsItWouldALiveCandidate() {
        SemanticCache cache = cache(new LexicalOverlapHitVerifier(0.5));
        // Both texts embed east → cosine 1.0, but zero shared words: the verifier's rejection
        // proves text b's content actually reached it under "q" (without it, lexical accepts).
        assertThat(cache.probePair(part("alpha beta gamma"), part("delta epsilon zeta"))
                .verifierAccepts()).isFalse();
        assertThat(cache.probePair(part("alpha beta gamma"), part("alpha beta gamma delta"))
                .verifierAccepts()).isTrue();
    }

    @Test
    void acceptingVerifierAcceptsAndIdsAreTheConfigSelectors() {
        assertThat(cache(new AcceptingHitVerifier())
                .probePair(part("alpha"), part("zulu")).verifierAccepts()).isTrue();
        assertThat(cache(new AcceptingHitVerifier()).verifierId()).isEqualTo("none");
        assertThat(cache(new LexicalOverlapHitVerifier(0.5)).verifierId()).isEqualTo("lexical");
    }

    @Test
    void probeIsReadOnly() {
        // M-PROBE-READ-ONLY: after probing a pair, a lookup for either text still misses —
        // the probe stored no vector and no response.
        SemanticCache cache = cache(new AcceptingHitVerifier());
        cache.probePair(part("sailing east today"), part("sailing east tomorrow"));
        assertThat(cache.lookup(List.of(part("sailing east today")), "_anon", "scope")).isEmpty();
        assertThat(cache.lookup(List.of(part("sailing east tomorrow")), "_anon", "scope")).isEmpty();
    }

    private static ContentPart part(String text) {
        return new ContentPart.TextPart(text);
    }

    private static CacheProperties props() {
        return new CacheProperties(true, "exact", "v1", 20, false,
                new CacheProperties.L1(10_000, 15),
                new CacheProperties.L2(24, 0.85),
                Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, "hashing-text-v1", false)),
                Map.of());
    }
}
