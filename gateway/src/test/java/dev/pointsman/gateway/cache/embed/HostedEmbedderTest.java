package dev.pointsman.gateway.cache.embed;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.cache.CacheProperties;
import dev.pointsman.gateway.cache.CacheThresholds;
import dev.pointsman.gateway.cache.SemanticCache;
import dev.pointsman.gateway.cache.content.ContentPart;
import dev.pointsman.gateway.cache.index.InMemoryVectorIndex;
import dev.pointsman.gateway.cache.index.VectorIndex;
import dev.pointsman.gateway.cache.store.CaffeineResponseStore;
import dev.pointsman.gateway.cache.verify.AcceptingHitVerifier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.mock.env.MockEnvironment;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Fix 3: hosted embedding as an operator choice. The three properties the order demands, pinned:
 * the window comes from the embedder (declared config it REPORTS, never a guard-side number);
 * network on the request path means timeout + fail-open (errors throw into the cache's fail-open
 * machinery); and switching embedders must not mix vector spaces (id/dimension/window in the
 * fingerprint - pinned in EmbedderFingerprintTest - plus the DIMENSION boot guard here: a
 * fixed-dimension index must refuse an embedder of another width instead of failing per-op).
 */
class HostedEmbedderTest {

    @RegisterExtension
    static WireMockExtension wm = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    private static final String EMBEDDING_DOC = """
            {"object":"list","data":[{"object":"embedding","index":0,
              "embedding":[3.0, 4.0]}],"model":"text-embed-x"}""";

    private HostedTextEmbedder embedder(int maxTokens) {
        return new HostedTextEmbedder(wm.baseUrl(), "text-embed-x", maxTokens, "sk-test", 1000);
    }

    @Test
    @DisplayName("the probe proves the endpoint, derives the dimension, and normalises")
    void probeDerivesDimensionAndNormalises() {
        wm.stubFor(post(urlEqualTo("/v1/embeddings")).willReturn(okJson(EMBEDDING_DOC)));
        HostedTextEmbedder e = embedder(8192);
        e.warmUp();

        assertThat(e.ready()).isTrue();
        assertThat(e.dimension()).as("derived from the probe, never configured").isEqualTo(2);
        float[] v = e.embed(new ContentPart.TextPart("hello"));
        assertThat(v[0]).isCloseTo(0.6f, org.assertj.core.api.Assertions.within(1e-4f)); // 3/5
        assertThat(v[1]).isCloseTo(0.8f, org.assertj.core.api.Assertions.within(1e-4f)); // 4/5
        wm.verify(postRequestedFor(urlEqualTo("/v1/embeddings"))
                .withHeader("Authorization", equalTo("Bearer sk-test")));
    }

    @Test
    @DisplayName("the window is the embedder's declared number, and fits() enforces it")
    void theWindowIsDeclaredAndEnforced() {
        HostedTextEmbedder e = embedder(10);   // 10 tokens ~ 40 chars at the chars/4 heuristic
        assertThat(e.maxInputTokens()).isEqualTo(10);
        assertThat(e.fits(new ContentPart.TextPart("short prompt"))).isTrue();
        assertThat(e.fits(new ContentPart.TextPart("x".repeat(200)))).isFalse();
    }

    @Test
    @DisplayName("choosing hosted without declaring the window refuses loudly")
    void anUndeclaredWindowRefuses() {
        assertThatThrownBy(() -> embedder(0))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("max-input-tokens");
    }

    @Test
    @DisplayName("a dead endpoint throws into fail-open and the embedder stays not-ready")
    void aDeadEndpointThrowsAndStaysNotReady() {
        wm.stubFor(post(urlEqualTo("/v1/embeddings")).willReturn(aResponse().withStatus(503)));
        HostedTextEmbedder e = embedder(8192);
        assertThatThrownBy(e::warmUp).isInstanceOf(RuntimeException.class);
        assertThat(e.ready()).as("never ready without one PROVEN embed").isFalse();
        assertThatThrownBy(() -> e.embed(new ContentPart.TextPart("hello")))
                .as("errors throw - the cache's fail-open catch owns the consequence")
                .isInstanceOf(RuntimeException.class);
    }

    @Test
    @DisplayName("M-DIM-GUARD: a fixed-dimension index refuses an embedder of another width at boot")
    void aFixedDimensionIndexRefusesAMismatchedEmbedderAtBoot() {
        // Vectors of different widths are not comparable and a fixed-schema index (Redis
        // RediSearch, DIM 384) cannot even store them; failing per-operation would be a silent
        // dead semantic tier. The mismatch must refuse at construction, actionably.
        wm.stubFor(post(urlEqualTo("/v1/embeddings")).willReturn(okJson(EMBEDDING_DOC)));
        HostedTextEmbedder twoDim = embedder(8192);
        twoDim.warmUp();   // dimension = 2

        VectorIndex fixed384 = new InMemoryVectorIndex() {
            @Override public int dimension() { return 384; }
        };
        CacheProperties props = new CacheProperties(true, null, null, 20, false, null, null,
                Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, "hosted", false)),
                null);
        assertThatThrownBy(() -> new SemanticCache(List.of(twoDim), fixed384,
                new CaffeineResponseStore(100, Duration.ofHours(1)), new AcceptingHitVerifier(),
                new CacheThresholds(new MockEnvironment(), props), true, props))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("dimension");
    }
}
