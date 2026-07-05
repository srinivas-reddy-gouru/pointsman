package io.illg.gateway.ratelimit;

import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.identity.IdentityBundle.Limits;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.within;

/** {@link TpmDimension}: estimate-before / reconcile-after through {@code adjust}, and fail-OPEN. */
class TpmDimensionTest extends AbstractRedisStrategyTest {

    @Test
    void reservesAnEstimateThenReconcilesToTheRealTokenCount() {
        RateLimitProperties props = new RateLimitProperties();
        props.setTpmWindowMillis(86_400_000);   // no refill during the test
        TpmDimension tpm = new TpmDimension(new RateLimiter(),
                new RateLimitStrategyRegistry(List.of(new TokenBucketStrategy(executor)), "token-bucket"), props);

        UUID keyId = UUID.randomUUID();
        IdentityBundle bundle = io.illg.gateway.identity.TestBundles.bundle(keyId, true, null, null, null,
                new Limits(null, 10_000, null, null, null),   // key tpm = 10 000
                Limits.NONE, Limits.NONE, Limits.NONE, Map.of(), List.of());

        TpmReservation reservation = tpm.reserve(bundle, "gpt-4", "chat", 500);   // estimate 500
        assertThat(reservation.allowed()).isTrue();

        reservation.reconcile(700);   // real usage was 700 → consume 200 more

        String bucket = TokenBucketStrategy.bucketKey(new CounterKey("tpm:key=" + keyId, "gpt-4", "chat"));
        double tokens = Double.parseDouble((String) raw.opsForHash().get(bucket, "tokens"));
        assertThat(tokens).isCloseTo(9_300.0, within(1.0));   // 10000 − 700 (not −500)
    }

    @Test
    void deniesWhenTheReserveWouldExceedTheTokenBudget() {
        RateLimitProperties props = new RateLimitProperties();
        props.setTpmWindowMillis(86_400_000);   // no refill during the test
        TpmDimension tpm = new TpmDimension(new RateLimiter(),
                new RateLimitStrategyRegistry(List.of(new TokenBucketStrategy(executor)), "token-bucket"), props);
        IdentityBundle bundle = io.illg.gateway.identity.TestBundles.bundle(UUID.randomUUID(), true, null, null, null,
                new Limits(null, 1_000, null, null, null),   // key tpm = 1 000
                Limits.NONE, Limits.NONE, Limits.NONE, Map.of(), List.of());

        assertThat(tpm.reserve(bundle, "gpt-4", "chat", 800).allowed()).isTrue();    // 800 ≤ 1000
        assertThat(tpm.reserve(bundle, "gpt-4", "chat", 800).allowed()).isFalse();   // 1600 > 1000 → deny
    }

    @Test
    void failsOpenAndReconcileIsANoOpWhenStoreDown() {
        RateLimitProperties props = new RateLimitProperties();
        props.setStrategy("throwing");
        TpmDimension tpm = new TpmDimension(new RateLimiter(),
                new RateLimitStrategyRegistry(List.of(new ThrowingStrategy()), "throwing"), props);
        IdentityBundle bundle = io.illg.gateway.identity.TestBundles.bundle(UUID.randomUUID(), true, null, null, null,
                new Limits(null, 10_000, null, null, null), Limits.NONE, Limits.NONE, Limits.NONE, Map.of(), List.of());

        TpmReservation reservation = tpm.reserve(bundle, "gpt-4", "chat", 500);

        assertThat(reservation.allowed()).isTrue();   // store down → admit
        // Failed-open reservation carries a null AcquireOutcome → reconcile must be a GUARDED no-op, not an NPE.
        assertThatCode(() -> reservation.reconcile(700)).doesNotThrowAnyException();
    }
}
