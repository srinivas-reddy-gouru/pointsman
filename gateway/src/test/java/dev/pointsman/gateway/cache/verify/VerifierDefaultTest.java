package dev.pointsman.gateway.cache.verify;

import dev.pointsman.gateway.cache.CacheBackendConfig;
import dev.pointsman.gateway.cache.CacheProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M-VERIFY-DEFAULT-ON: lexical hit verification is the DEFAULT, not advice. The docs prescribed
 * pairing verification with the risky context modes and nothing enforced it (a filed finding);
 * below the embedder's window two prompts can still share enough text to clear cosine while
 * asking different questions, so the secondary check runs unless an operator explicitly opts
 * out with {@code pointsman.cache.verification=none}.
 */
class VerifierDefaultTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(CacheBackendConfig.class)
            .withBean(SimpleMeterRegistry.class)
            .withBean(CacheProperties.class,
                    () -> new CacheProperties(true, null, null, 20, false, null, null, null, null))
            // hashing: the verifier pin must not depend on the ~90 MB model download
            .withPropertyValues("pointsman.cache.embedder=hashing");

    @Test
    @DisplayName("no verification property -> the LEXICAL verifier is in force")
    void unsetMeansLexical() {
        runner.run(ctx -> assertThat(ctx.getBean(HitVerifier.class))
                .isInstanceOf(LexicalOverlapHitVerifier.class));
    }

    @Test
    @DisplayName("verification=none is an explicit operator opt-out")
    void noneIsAnExplicitOptOut() {
        runner.withPropertyValues("pointsman.cache.verification=none")
                .run(ctx -> assertThat(ctx.getBean(HitVerifier.class))
                        .isInstanceOf(AcceptingHitVerifier.class));
    }
}
