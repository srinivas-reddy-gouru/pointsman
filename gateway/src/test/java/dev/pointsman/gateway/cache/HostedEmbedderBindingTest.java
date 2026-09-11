package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.cache.embed.ContentEmbedder;
import dev.pointsman.gateway.cache.embed.HostedTextEmbedder;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The hosted embedder's REQUIRED settings, pinned where the requirement actually lives: at the
 * Spring binding, not only at the constructor.
 *
 * <p>{@code HostedEmbedderTest} proves that {@code new HostedTextEmbedder(..., 0, ...)} refuses.
 * What connects "the operator left the property out" to that refusal is one character in
 * {@code CacheBackendConfig}: the {@code :0} default on the {@code @Value}. Nothing pinned it.
 * Change it to {@code :512} and a required setting becomes an optional one with a silent
 * default, the documentation stays true to a refusal that no longer happens, and no test fails.
 * This class fails.
 *
 * <p>Same lightweight runner as {@code VerifierDefaultTest}: no Spring Boot application, no
 * Tomcat, no stores, so the estate's boot count does not move. The endpoint is a closed local
 * port on purpose - the boot probe's failure must NOT fail the boot (the cache is never
 * load-bearing), and pinning that here keeps the positive case honest about what it proves.
 */
class HostedEmbedderBindingTest {

    private static ApplicationContextRunner runner(String... properties) {
        return new ApplicationContextRunner()
                .withUserConfiguration(CacheBackendConfig.class)
                .withBean(SimpleMeterRegistry.class)
                .withBean(CacheProperties.class,
                        () -> new CacheProperties(true, null, null, 20, false, null, null, null, null))
                .withPropertyValues("pointsman.cache.embedder=hosted")
                .withPropertyValues(properties);
    }

    /** Every message up the cause chain, so the assertion reads the refusal wherever Spring wrapped it. */
    private static String causes(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause()) {
            sb.append(c.getMessage()).append(" | ");
        }
        return sb.toString();
    }

    @Test
    @DisplayName("hosted selected, max-input-tokens absent: the context refuses, naming the property")
    void anAbsentWindowRefusesTheBoot() {
        runner("pointsman.cache.hosted.base-url=http://127.0.0.1:9",
               "pointsman.cache.hosted.model=text-embed-x")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(causes(ctx.getStartupFailure()))
                            .as("absent -> the :0 sentinel -> the constructor's refusal, by name")
                            .contains("pointsman.cache.hosted.max-input-tokens")
                            .contains("required");
                });
    }

    @Test
    @DisplayName("hosted selected, window declared: it binds, and a dead endpoint does not fail the boot")
    void aDeclaredWindowBinds() {
        runner("pointsman.cache.hosted.base-url=http://127.0.0.1:9",
               "pointsman.cache.hosted.model=text-embed-x",
               "pointsman.cache.hosted.max-input-tokens=512")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    ContentEmbedder embedder = ctx.getBean(ContentEmbedder.class);
                    assertThat(embedder).isInstanceOf(HostedTextEmbedder.class);
                    assertThat(embedder.maxInputTokens())
                            .as("the declared window is what the skip guard will read")
                            .isEqualTo(512);
                    assertThat(embedder.ready())
                            .as("the probe failed against a closed port; the embedder starts NOT READY "
                                    + "rather than failing the boot")
                            .isFalse();
                });
    }

    @Test
    @DisplayName("hosted selected without base-url or model: refused before the window is even checked")
    void anAbsentEndpointRefusesTheBoot() {
        runner("pointsman.cache.hosted.max-input-tokens=512")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(causes(ctx.getStartupFailure()))
                            .contains("pointsman.cache.hosted.base-url")
                            .contains("pointsman.cache.hosted.model");
                });
    }
}
