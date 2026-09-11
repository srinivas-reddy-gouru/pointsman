package dev.pointsman.gateway.cache.embed;

import dev.pointsman.gateway.cache.CacheProperties;
import dev.pointsman.gateway.cache.CacheThresholds;
import dev.pointsman.gateway.cache.SemanticCache;
import dev.pointsman.gateway.cache.index.InMemoryVectorIndex;
import dev.pointsman.gateway.cache.store.CaffeineResponseStore;
import dev.pointsman.gateway.cache.verify.AcceptingHitVerifier;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.mock.env.MockEnvironment;

import java.time.Duration;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The embedder-drift guard across the hashing<->MiniLM switch (including the auto-detect FALLBACK
 * path): both embedders share dimension 384 (a deliberate drop-in), so the ONLY thing separating
 * their L2 namespaces is the {@code id()} folded into {@link SemanticCache#embedderFingerprint()}.
 * If the ids ever collided, a deployment that flips - or falls back - between embedders would serve
 * vectors computed under the other: lexical vectors answering semantic queries, silently.
 */
class EmbedderFingerprintTest {

    @RegisterExtension
    static WireMockExtension wm = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    /**
     * The hosted embedder is the one whose window is OPERATOR-SUPPLIED and freely changeable, so
     * its repartitioning is the case that most needs pinning - and it was the one case this class
     * did not cover. The dimension comes from the probe (2, here), the model from config, and the
     * window from {@code max-input-tokens}; change any of the three and the L2 scope moves.
     */
    @Test
    void aHostedEmbedderFingerprintsByModelProbedDimensionAndDeclaredWindow() {
        wm.stubFor(post(urlEqualTo("/v1/embeddings")).willReturn(okJson(
                "{\"object\":\"list\",\"data\":[{\"object\":\"embedding\",\"index\":0,"
                        + "\"embedding\":[3.0,4.0]}],\"model\":\"text-embed-x\"}")));

        HostedTextEmbedder wide = new HostedTextEmbedder(wm.baseUrl(), "text-embed-x", 8192, null, 1000);
        wide.warmUp();
        assertThat(fingerprintOf(wide)).isEqualTo("text:hosted-text-embed-x:2:w8192");

        // The same model behind a narrower declared window is a DIFFERENT scope: vectors the
        // provider computed for a 4096-token prompt are not comparable with 8192-token ones.
        HostedTextEmbedder narrow = new HostedTextEmbedder(wm.baseUrl(), "text-embed-x", 4096, null, 1000);
        narrow.warmUp();
        assertThat(fingerprintOf(narrow))
                .isEqualTo("text:hosted-text-embed-x:2:w4096")
                .isNotEqualTo(fingerprintOf(wide));

        // And a different model name partitions on its own, window and dimension unchanged.
        HostedTextEmbedder otherModel = new HostedTextEmbedder(wm.baseUrl(), "text-embed-y", 8192, null, 1000);
        otherModel.warmUp();
        assertThat(fingerprintOf(otherModel)).isNotEqualTo(fingerprintOf(wide));
    }

    @Test
    void hashingAndMiniLmProduceDisjointFingerprintsDespiteSharingTheDimension() {
        HashingTextEmbedder hashing = new HashingTextEmbedder();
        // The model is irrelevant to the identity contract (namespace/id/dimension are constants);
        // null keeps this test free of the ~90 MB ONNX artifact, per the fast-suite constraint.
        MiniLmTextEmbedder minilm = new MiniLmTextEmbedder(null);

        // Same dimension - the whole point of the drop-in - so dimension alone CANNOT partition.
        assertThat(hashing.dimension()).isEqualTo(384);
        assertThat(minilm.dimension()).isEqualTo(384);
        assertThat(hashing.namespace()).isEqualTo(minilm.namespace());   // both "text"

        // The id is the partitioning signal.
        assertThat(hashing.id()).isNotEqualTo(minilm.id());

        // And it flows through the REAL fingerprint (namespace:id:dimension) the L2 scope folds in.
        assertThat(fingerprintOf(hashing)).isNotEqualTo(fingerprintOf(minilm));
        assertThat(fingerprintOf(hashing)).isEqualTo("text:hashing-text-v1:384:winf");

        // M-SPACE-PARTITION, the window axis: two embedders identical except for the window they
        // actually read produce INCOMPARABLE vectors for long inputs (one saw a fragment), so the
        // window is part of the fingerprint and a window change repartitions the scope.
        ContentEmbedder narrow = new HashingTextEmbedder() {
            @Override public int maxInputTokens() { return 512; }
        };
        assertThat(fingerprintOf(narrow)).isNotEqualTo(fingerprintOf(hashing));
        // The exact minilm fingerprint, including the window DERIVED from the baked artifact
        // (no model, no network - the 1-arg ctor derives from the classpath tokenizer alone).
        assertThat(minilm.maxInputTokens()).isEqualTo(512);
        assertThat(fingerprintOf(minilm)).isEqualTo("text:minilm-all-MiniLM-L6-v2-tok512:384:w512");
    }

    private static String fingerprintOf(ContentEmbedder embedder) {
        CacheProperties props = new CacheProperties(true, "exact", "v1", 20, false,
                new CacheProperties.L1(10_000, 15),
                new CacheProperties.L2(24, 0.85),
                java.util.Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, embedder.id(), false)),
                java.util.Map.of());
        return new SemanticCache(List.of(embedder), new InMemoryVectorIndex(),
                new CaffeineResponseStore(10, Duration.ofMinutes(1)), new AcceptingHitVerifier(),
                new CacheThresholds(new MockEnvironment(), props), true, props)
                .embedderFingerprint();
    }
}
