package io.illg.gateway.cache;

import io.illg.gateway.cache.embed.ContentEmbedder;
import io.illg.gateway.cache.embed.HashingTextEmbedder;
import io.illg.gateway.cache.embed.MiniLmTextEmbedder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The auto-detect policy behind the unset default ({@code CacheBackendConfig.autoDetect}) — proven
 * with a throwing loader, so the fast suite never touches the network or the ~90 MB model:
 * semantic-when-possible, lexical fallback that is loud and observable, and refusable via
 * {@code illg.cache.require-semantic}.
 */
class EmbedderAutoDetectTest {

    private static final RuntimeException OFFLINE =
            new IllegalStateException("simulated: no network / model artifact missing");

    @Test
    void fallsBackToLexicalHashingWhenTheModelCannotLoad() {
        ContentEmbedder e = CacheBackendConfig.autoDetect(() -> { throw OFFLINE; }, false);

        assertThat(e).isInstanceOf(HashingTextEmbedder.class);   // boots degraded, never won't-start
    }

    @Test
    void requireSemanticTurnsALoadFailureIntoAHardBootFailure() {
        assertThatThrownBy(() -> CacheBackendConfig.autoDetect(() -> { throw OFFLINE; }, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("require-semantic")
                .hasMessageContaining("refusing to start")
                .hasCause(OFFLINE);
    }

    @Test
    void usesMiniLmWhenTheLoaderSucceeds() {
        ContentEmbedder minilm = new MiniLmTextEmbedder(null);   // identity only; never embeds here

        assertThat(CacheBackendConfig.autoDetect(() -> minilm, false)).isSameAs(minilm);
        assertThat(CacheBackendConfig.autoDetect(() -> minilm, true)).isSameAs(minilm);
    }

    @Test
    void theSemanticGaugeAnswersAmIRunningSemanticOrLexical() {
        SimpleMeterRegistry semanticReg = new SimpleMeterRegistry();
        CacheBackendConfig.registerSemanticGauge(semanticReg, true);
        assertThat(semanticReg.get("gateway.cache.embedder.semantic").gauge().value()).isEqualTo(1.0);

        SimpleMeterRegistry lexicalReg = new SimpleMeterRegistry();
        CacheBackendConfig.registerSemanticGauge(lexicalReg, false);
        assertThat(lexicalReg.get("gateway.cache.embedder.semantic").gauge().value()).isEqualTo(0.0);
    }
}
