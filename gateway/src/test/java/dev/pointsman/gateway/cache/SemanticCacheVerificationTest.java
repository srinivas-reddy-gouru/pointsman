package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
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

/**
 * Proves the {@link HitVerifier} seam integrates into {@link SemanticCache}. A constant embedder
 * makes <em>every</em> text embed to the same vector (cosine always 1.0), so the verifier — not the
 * embedding — is the sole discriminator between a hit and a miss.
 */
class SemanticCacheVerificationTest {

    /** Embeds any text to the same unit vector → cosine is always 1.0. */
    static final class ConstantEmbedder implements ContentEmbedder {
        @Override public float[] embed(ContentPart part) { return new float[]{1f, 0f, 0f}; }
        @Override public int dimension() { return 3; }
        @Override public String namespace() { return "text"; }
        @Override public Modality modality() { return Modality.TEXT; }
        @Override public String id() { return "constant-test-v1"; }
    }

    private static final List<ContentPart> STORED = List.of(new ContentPart.TextPart("alpha beta gamma delta"));

    private SemanticCache cache(HitVerifier verifier) {
        CacheProperties props = props();
        return new SemanticCache(List.of(new ConstantEmbedder()), new InMemoryVectorIndex(),
                new CaffeineResponseStore(100, Duration.ofHours(1)), verifier,
                new CacheThresholds(new org.springframework.mock.env.MockEnvironment(), props), true, props);
    }

    @Test
    void noVerificationServesTheEmbeddingCloseHit() {
        SemanticCache cache = cache(new AcceptingHitVerifier());
        cache.store(STORED, "_anon", "scope", resp("answer"));

        // Different words, but cosine 1.0 and no verification → hit (baseline / today's behaviour).
        assertThat(cache.lookup(List.of(new ContentPart.TextPart("zulu yankee xray")), "_anon", "scope"))
                .isPresent();
    }

    @Test
    void lexicalVerificationRejectsDisjointQuery() {
        SemanticCache cache = cache(new LexicalOverlapHitVerifier(0.5));
        cache.store(STORED, "_anon", "scope", resp("answer"));

        // cosine 1.0 but zero shared words → the verifier turns the false positive into a miss.
        assertThat(cache.lookup(List.of(new ContentPart.TextPart("zulu yankee xray")), "_anon", "scope"))
                .isEmpty();
    }

    @Test
    void lexicalVerificationAcceptsOverlappingQuery() {
        SemanticCache cache = cache(new LexicalOverlapHitVerifier(0.5));
        cache.store(STORED, "_anon", "scope", resp("answer"));

        // {alpha,beta,gamma} vs stored {alpha,beta,gamma,delta}: 3/4 = 0.75 ≥ 0.5 → hit.
        assertThat(cache.lookup(List.of(new ContentPart.TextPart("alpha beta gamma")), "_anon", "scope"))
                .isPresent();
    }

    private static ChatCompletionResponse resp(String content) {
        return new ChatCompletionResponse("id", "chat.completion", 1L, "m",
                List.of(new ChatChoice(0, new ChatMessage("assistant", content), "stop")), null);
    }

    private static CacheProperties props() {
        return new CacheProperties(true, "exact", "v1", 20, false,
                new CacheProperties.L1(10_000, 15),
                new CacheProperties.L2(24, 0.85),
                Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, "hashing-text-v1", false)),
                Map.of());
    }
}
