package dev.pointsman.gateway.routing.bandit;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The flip must be a CONFIG change and a restart, never a rebuild - so the binding itself is
 * pinned, with real {@code @ConfigurationProperties} binding rather than a hand-built bean. (A
 * bean handed to {@code ApplicationContextRunner.withBean} skips binding entirely, which is how a
 * pin in this project once passed while proving nothing.)
 */
class RewardCompositionBindingTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(RewardCompositionProperties.class)
    static class Config { }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Config.class);

    /** M-COMPOSITION-BINDS. The documented key selects the shape, through real relaxed binding. */
    @Test
    void M_COMPOSITION_BINDS_theDocumentedKeySelectsTheShape() {
        runner.withPropertyValues("pointsman.bandit.composition.active=rate")
                .run(ctx -> assertThat(ctx.getBean(RewardCompositionProperties.class).active())
                        .isEqualTo(RewardComposition.RATE));
        runner.withPropertyValues("pointsman.bandit.composition.active=RATE")
                .run(ctx -> assertThat(ctx.getBean(RewardCompositionProperties.class).active())
                        .isEqualTo(RewardComposition.RATE));
        runner.withPropertyValues("pointsman.bandit.composition.active=additive")
                .run(ctx -> assertThat(ctx.getBean(RewardCompositionProperties.class).active())
                        .isEqualTo(RewardComposition.ADDITIVE));
    }

    /**
     * M-COMPOSITION-DEFAULT-IS-UNSTATED. With the block absent the default is the shipped shape,
     * and it is chosen in exactly ONE place (the record's compact constructor). This is the pin
     * that would catch a default restated into application.yml - the failure mode that once
     * shipped the cache verifier flip off while a test said it was on.
     */
    @Test
    void M_COMPOSITION_DEFAULT_IS_UNSTATED_andChosenInExactlyOnePlace() {
        runner.run(ctx -> assertThat(ctx.getBean(RewardCompositionProperties.class).active())
                .isEqualTo(RewardComposition.ADDITIVE));
    }
}
