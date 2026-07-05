package io.illg.gateway.ratelimit;

import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.identity.IdentityBundle.Limits;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link RpmDimension}: the hard pre-call happy path, and fail-OPEN on a store outage. */
class RpmDimensionTest extends AbstractRedisStrategyTest {

    @Test
    void admitsUnderTheKeyRpmLimitThenRejects() {
        RateLimitProperties props = new RateLimitProperties();
        props.setRpmWindowMillis(86_400_000);   // 24h → no refill during the test
        RpmDimension rpm = new RpmDimension(new RateLimiter(),
                new RateLimitStrategyRegistry(List.of(new TokenBucketStrategy(executor)), "token-bucket"), props);
        IdentityBundle bundle = keyRpm(2);

        assertThat(rpm.check(bundle, "gpt-4", "chat").allowed()).isTrue();
        assertThat(rpm.check(bundle, "gpt-4", "chat").allowed()).isTrue();
        assertThat(rpm.check(bundle, "gpt-4", "chat").allowed()).isFalse();   // 3rd exceeds rpm=2
    }

    @Test
    void failsOpenWhenTheStoreIsDown() {
        RateLimitProperties props = new RateLimitProperties();
        props.setStrategy("throwing");
        RpmDimension rpm = new RpmDimension(new RateLimiter(),
                new RateLimitStrategyRegistry(List.of(new ThrowingStrategy()), "throwing"), props);

        assertThat(rpm.check(keyRpm(2), "gpt-4", "chat").allowed()).isTrue();   // store down → admit
    }

    private static IdentityBundle keyRpm(int rpm) {
        return io.illg.gateway.identity.TestBundles.bundle(UUID.randomUUID(), true, null, null, null,
                new Limits(rpm, null, null, null, null), Limits.NONE, Limits.NONE, Limits.NONE, Map.of(), List.of());
    }
}
