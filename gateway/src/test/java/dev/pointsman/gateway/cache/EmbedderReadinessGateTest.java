package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.cache.content.ContentPart;
import dev.pointsman.gateway.cache.embed.ContentEmbedder;
import dev.pointsman.gateway.cache.embed.HashingTextEmbedder;
import dev.pointsman.gateway.cache.embed.MiniLmTextEmbedder;
import dev.pointsman.gateway.cache.index.InMemoryVectorIndex;
import dev.pointsman.gateway.cache.store.CaffeineResponseStore;
import dev.pointsman.gateway.cache.verify.AcceptingHitVerifier;
import org.junit.jupiter.api.Test;
import org.springframework.ai.transformers.TransformersEmbeddingModel;
import org.springframework.mock.env.MockEnvironment;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The embedder readiness gate on the L2 semantic cache — miss-until-warm. A MiniLM that is loaded
 * but not yet proven must yield a cache MISS: never a lexical-fallback hit (which would silently
 * violate {@code require-semantic}), never a block, never a wait. The hashing embedder is born ready
 * (nothing to load), so the gate is a no-op for the fast suite and deliberate hashing deployments.
 * Deterministic by construction: the model is a stub — no cold-start race, no network.
 */
class EmbedderReadinessGateTest {

    private static final List<ContentPart> PARTS =
            List.of(new ContentPart.TextPart("What is the capital of France?"));

    @Test
    void aMiniLmThatIsNotWarmYetMissesInsteadOfServingOrBlocking() {
        TransformersEmbeddingModel model = mock(TransformersEmbeddingModel.class);
        when(model.embed(anyString())).thenReturn(unitVector());
        MiniLmTextEmbedder minilm = new MiniLmTextEmbedder(model);
        SemanticCache cache = cacheWith(minilm);

        // Warm-up window: store is a no-op, lookup is a MISS — and the unproven model is never asked.
        assertThat(minilm.ready()).isFalse();
        cache.store(PARTS, "_anon", "scope", resp("Paris."));
        assertThat(cache.lookup(PARTS, "_anon", "scope")).isEmpty();
        verify(model, never()).embed(anyString());

        // One successful end-to-end embed flips ready → normal semantic service resumes.
        minilm.warmUp();
        assertThat(minilm.ready()).isTrue();
        cache.store(PARTS, "_anon", "scope", resp("Paris."));
        assertThat(cache.lookup(PARTS, "_anon", "scope")).isPresent();
    }

    @Test
    void hashingIsBornReadyAndTheGateNeverSuppressesIt() {
        HashingTextEmbedder hashing = new HashingTextEmbedder();
        assertThat(hashing.ready()).isTrue();      // interface default: nothing to load

        SemanticCache cache = cacheWith(hashing);
        cache.store(PARTS, "_anon", "scope", resp("Paris."));
        assertThat(cache.lookup(PARTS, "_anon", "scope")).isPresent();
    }

    @Test
    void aDegenerateProbeRefusesToMarkReady() {
        TransformersEmbeddingModel model = mock(TransformersEmbeddingModel.class);
        when(model.embed(anyString())).thenReturn(new float[384]);   // session runs, output is garbage
        MiniLmTextEmbedder minilm = new MiniLmTextEmbedder(model);

        assertThatThrownBy(minilm::warmUp)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("readiness probe");
        assertThat(minilm.ready()).isFalse();
    }

    private static SemanticCache cacheWith(ContentEmbedder embedder) {
        CacheProperties props = new CacheProperties(true, "exact", "v1", 20, false,
                new CacheProperties.L1(10_000, 15),
                new CacheProperties.L2(24, 0.85),
                Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, embedder.id(), false)),
                Map.of());
        return new SemanticCache(List.of(embedder), new InMemoryVectorIndex(),
                new CaffeineResponseStore(10, Duration.ofMinutes(1)), new AcceptingHitVerifier(),
                new CacheThresholds(new MockEnvironment(), props), true, props);
    }

    private static ChatCompletionResponse resp(String content) {
        return new ChatCompletionResponse("id", "chat.completion", 1L, "m",
                List.of(new ChatChoice(0, new ChatMessage("assistant", content), "stop")), null);
    }

    private static float[] unitVector() {
        float[] v = new float[384];
        v[0] = 1f;
        return v;
    }
}
