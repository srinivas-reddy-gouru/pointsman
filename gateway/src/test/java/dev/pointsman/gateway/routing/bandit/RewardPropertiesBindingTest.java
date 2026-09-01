package dev.pointsman.gateway.routing.bandit;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The knob binds THROUGH RELAXED BINDING FROM AN ENVIRONMENT-VARIABLE SPELLING, not just from a
 * hand-built record. This class exists because the first shape of the per-task override was a
 * {@code Map<String,Double>} and the live stack found it dead: an environment variable cannot
 * address a camelCase map key, so the map bound from yaml and silently ignored the
 * {@code POINTSMAN_..._BY_TASK_KNOWLEDGE} spelling this deployment actually uses - the fifth
 * documented-but-never-routed configuration this program has found, and the first at the binding
 * layer. A unit test that constructs the record by hand cannot see that: only binding can. This
 * runner drives the relaxed binder the way Boot does at boot.
 */
class RewardPropertiesBindingTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(RewardProperties.class)
    static class Config { }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Config.class);

    @Test
    void theGlobalPreferenceBindsFromTheEnvironmentSpelling() {
        runner.withPropertyValues("pointsman.bandit.reward.quality-preference=0.8")
                .run(ctx -> assertThat(ctx.getBean(RewardProperties.class).qualityPreference())
                        .isEqualTo(0.8));
    }

    @Test
    void thePerTaskOverrideBindsFromTheEnvironmentSpelling() {
        runner.withPropertyValues(
                        "pointsman.bandit.reward.quality-preference=0.3",
                        "pointsman.bandit.reward.quality-preference-by-task=knowledge=0.9,code=0.7")
                .run(ctx -> {
                    RewardProperties p = ctx.getBean(RewardProperties.class);
                    assertThat(p.qualityPreferenceFor("knowledge")).isEqualTo(0.9);
                    assertThat(p.qualityPreferenceFor("code")).isEqualTo(0.7);
                    assertThat(p.qualityPreferenceFor("chat")).isEqualTo(0.3);   // falls to global
                });
    }

    @Test
    void anOutOfRangePerTaskValueRefusesToBind() {
        runner.withPropertyValues(
                        "pointsman.bandit.reward.quality-preference-by-task=knowledge=1.5")
                .run(ctx -> assertThat(ctx.getStartupFailure())
                        .as("an out-of-range per-task value must fail the context, not bind silently")
                        .isNotNull()
                        .hasRootCauseInstanceOf(IllegalArgumentException.class));
    }

    @Test
    void anOutOfRangeGlobalRefusesToBind() {
        runner.withPropertyValues("pointsman.bandit.reward.quality-preference=1.5")
                .run(ctx -> assertThat(ctx.getStartupFailure()).isNotNull());
    }
}
