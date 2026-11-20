package dev.pointsman.gateway.cache;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The MockEnvironment stands in for the live {@link org.springframework.core.env.Environment} that
 * Spring Cloud's writable {@code POST /actuator/env} (and {@code /actuator/refresh}) mutates at
 * runtime — so changing the property and re-reading proves the threshold retunes without a restart.
 */
class CacheThresholdsTest {

    private static CacheProperties props() {
        return new CacheProperties(true, "exact", "v1", 20, false,
                new CacheProperties.L1(10_000, 15),
                new CacheProperties.L2(24, 0.85),
                Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, "e", false)),
                Map.of());
    }

    @Test
    void fallsBackToBoundDefaultWhenNoOverride() {
        var thresholds = new CacheThresholds(new MockEnvironment(), props());
        assertThat(thresholds.thresholdFor(Modality.TEXT)).isEqualTo(0.92);
    }

    @Test
    void liveEnvironmentOverrideTakesEffectWithoutRestart() {
        MockEnvironment env = new MockEnvironment();
        var thresholds = new CacheThresholds(env, props());

        assertThat(thresholds.thresholdFor(Modality.TEXT)).isEqualTo(0.92);   // before

        env.setProperty("pointsman.cache.modalities.text.threshold", "0.97");      // operator retunes at runtime

        assertThat(thresholds.thresholdFor(Modality.TEXT)).isEqualTo(0.97);   // after — picked up live
    }

    /** v1 qualification Q01.02 (24 September 2026): a live value outside (0, 1], or not a number, is rejected and the
     *  bound value stays in force - it is never used (above 1 switches the tier off; at or below 0 matches anything),
     *  and a non-number no longer throws on the request path. A later valid value takes effect again. */
    @Test
    void anInvalidLiveOverrideIsRejectedAndTheBoundValueStays() {
        MockEnvironment env = new MockEnvironment();
        var thresholds = new CacheThresholds(env, props());
        double bound = thresholds.thresholdFor(Modality.TEXT);
        for (String invalid : new String[] {"1.5", "0", "-0.2", "not-a-number", "NaN"}) {
            env.setProperty("pointsman.cache.modalities.text.threshold", invalid);
            org.assertj.core.api.Assertions.assertThat(thresholds.thresholdFor(Modality.TEXT)).as(invalid).isEqualTo(bound);
        }
        env.setProperty("pointsman.cache.modalities.text.threshold", "0.97");
        org.assertj.core.api.Assertions.assertThat(thresholds.thresholdFor(Modality.TEXT)).isEqualTo(0.97);
    }
}
