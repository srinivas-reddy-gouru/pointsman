package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.cache.embed.ContentEmbedder;
import dev.pointsman.gateway.cache.embed.HashingTextEmbedder;
import dev.pointsman.gateway.cache.embed.MiniLmTextEmbedder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.transformers.TransformersEmbeddingModel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The auto-detect policy behind the unset default ({@code CacheBackendConfig.autoDetect}) — proven
 * with a throwing loader, so the fast suite never touches the network or the ~90 MB model:
 * semantic-when-possible, lexical fallback that is loud and observable, and refusable via
 * {@code pointsman.cache.require-semantic}. The gauge tests drive the REAL readiness path (stub model,
 * no network): semantic=1 requires a warmed embedder, so the gauge cannot lie during warm-up.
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
    void theGaugeReadsSemanticOnlyAfterTheModelProvesAnEmbed() {
        TransformersEmbeddingModel model = mock(TransformersEmbeddingModel.class);
        when(model.embed(anyString())).thenReturn(unitVector());
        MiniLmTextEmbedder minilm = new MiniLmTextEmbedder(model);

        SimpleMeterRegistry reg = new SimpleMeterRegistry();
        CacheBackendConfig.registerSemanticGauge(reg, minilm);
        assertThat(gaugeValue(reg)).isEqualTo(0.0);   // loaded-but-unproven must not read semantic

        minilm.warmUp();
        assertThat(gaugeValue(reg)).isEqualTo(1.0);   // flips only on a successful end-to-end embed
    }

    @Test
    void theGaugeReadsLexicalForTheHashingEmbedder() {
        SimpleMeterRegistry reg = new SimpleMeterRegistry();
        CacheBackendConfig.registerSemanticGauge(reg, new HashingTextEmbedder());

        assertThat(gaugeValue(reg)).isEqualTo(0.0);   // born ready, but lexical is never semantic=1
    }

    @Test
    void invalidWindowCheckLimitsFailBeforeAutoFallbackOrModelLoad() {
        var config = new CacheBackendConfig();
        var registry = new SimpleMeterRegistry();
        assertThatThrownBy(() -> config.autoDetectedTextEmbedder(
                new org.springframework.mock.env.MockEnvironment(), registry, false, "", "", false, true, 0, 0, 2))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must be positive");
        assertThatThrownBy(() -> config.forcedMiniLmTextEmbedder(registry, "", "", false, true, 0, 32, 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("must be positive");
    }

    @Test
    void invalidWorkerCountFailsBeforeAutoFallbackOrModelLoad() {
        var config = new CacheBackendConfig();
        var registry = new SimpleMeterRegistry();
        assertThatThrownBy(() -> config.autoDetectedTextEmbedder(
                new org.springframework.mock.env.MockEnvironment(), registry, false, "", "", true, true, -1, 32, 2))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("intra-op-threads");
        assertThatThrownBy(() -> config.forcedMiniLmTextEmbedder(registry, "", "", true, true, -1, 32, 2))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("intra-op-threads");
    }

    private static double gaugeValue(SimpleMeterRegistry reg) {
        return reg.get("gateway.cache.embedder.semantic").gauge().value();
    }

    private static float[] unitVector() {
        float[] v = new float[384];
        v[0] = 1f;
        return v;
    }

    /** v1 qualification Q01.02 (24 September 2026): an unknown or blank selection refuses NAMING the property and value. */
    @Test
    void anUnknownOrBlankEmbedderSelectionIsRefusedByName() {
        for (String bad : new String[] {"bogus", "", "  ", "minilm2"}) {
            assertThatThrownBy(() -> CacheBackendConfig.validateEmbedderSelection(bad)).as("'" + bad + "'")
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("pointsman.cache.embedder")
                    .hasMessageContaining("'" + bad + "'");
        }
        for (String good : new String[] {"auto", "minilm", "hashing", "hosted", "MiniLM"}) {
            assertThat(CacheBackendConfig.validateEmbedderSelection(good)).isEqualTo(good);
        }
    }

    /** A consumer that needs an embedder, like SemanticGroupRouter: on the real context such a bean was created
     *  BEFORE an ordinary guard bean, so the failure named a missing ContentEmbedder instead of the property. */
    static class NeedsAnEmbedder {
        NeedsAnEmbedder(ContentEmbedder embedder) { }
    }

    /** The same refusal through a Spring context: the startup failure names the property, not a missing bean. */
    @Test
    void anUnknownEmbedderFailsTheContextWithItsName() {
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withPropertyValues("pointsman.cache.embedder=bogus")
                .withBean("aaNeedsAnEmbedder", NeedsAnEmbedder.class)
                .withBean("embedderSelectionGuard", org.springframework.beans.factory.config.BeanFactoryPostProcessor.class,
                        CacheBackendConfig::embedderSelectionGuard)
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    StringBuilder causes = new StringBuilder();
                    for (Throwable c = ctx.getStartupFailure(); c != null; c = c.getCause()) causes.append(c.getMessage());
                    assertThat(causes.toString()).contains("pointsman.cache.embedder").contains("'bogus'");
                });
    }
}
