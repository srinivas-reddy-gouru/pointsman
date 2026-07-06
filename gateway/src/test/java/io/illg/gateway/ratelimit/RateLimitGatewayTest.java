package io.illg.gateway.ratelimit;

import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.identity.IdentityBundle.Limits;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Composition + cross-dimension rollback for {@link RateLimitGateway} against real Redis: the full
 * admission lifecycle (RPM → concurrency → TPM, then lease reconcile + release), and that a
 * mid-sequence denial leaves <b>nothing half-held</b> — an RPM increment sticks, but the concurrency slot
 * and TPM reserve roll back if a later dimension rejects.
 *
 * <p>Slice ③ (S4): budget is NO LONGER an admission dimension — enforcement moved to the per-attempt
 * {@link BudgetGate} inside the ladder (the reserve is the gate). So {@code admit()} composes RPM →
 * concurrency → TPM only; a tiny budget admits here and the money stop is the ladder's 402.
 */
class RateLimitGatewayTest extends AbstractRedisStrategyTest {

    private static final String MODEL = "gpt-4";
    private static final String TYPE = "chat";
    private static final BudgetOracle LEDGER_UNDER = (b, m, c) -> true;

    private RateLimitGateway gateway() {
        RateLimiter limiter = new RateLimiter();
        RateLimitStrategyRegistry registry = new RateLimitStrategyRegistry(
                List.of(new TokenBucketStrategy(executor), new FixedWindowStrategy(executor),
                        new SlidingWindowStrategy(executor)),
                "token-bucket");
        RateLimitProperties props = new RateLimitProperties();
        props.setRpmWindowMillis(86_400_000);   // 24h → no refill during the test
        props.setTpmWindowMillis(86_400_000);
        RpmDimension rpm = new RpmDimension(limiter, registry, props);
        TpmDimension tpm = new TpmDimension(limiter, registry, props);
        BudgetDimension budget = new BudgetDimension(limiter, registry, props, LEDGER_UNDER);
        ConcurrencyDimension conc = new ConcurrencyDimension(new ConcurrencyGauge(executor, 600_000));
        return new RateLimitGateway(rpm, conc, tpm, budget);
    }

    @Test
    void fullAdmissionReturnsALeaseThatReconcilesAndReleases() {
        RateLimitGateway gateway = gateway();
        UUID keyId = UUID.randomUUID();
        IdentityBundle bundle = keyLimits(keyId, 100, 10_000, new BigDecimal("10.00"), 10);

        Admission admission = gateway.admit(bundle, MODEL, TYPE, 500, new BigDecimal("0.50"), "req-1");

        assertThat(admission.allowed()).isTrue();
        assertThat(tokens("rpm:key=" + keyId)).isCloseTo(99.0, within(1.0));       // 1 RPM consumed
        assertThat(tokens("tpm:key=" + keyId)).isCloseTo(9_500.0, within(1.0));    // 500 TPM reserved
        assertThat(raw.opsForZSet().score("conc:key=" + keyId, "req-1")).isNotNull();   // concurrency held

        admission.lease().reconcile(700, new BigDecimal("0.70"));                  // real usage 700 tokens
        assertThat(tokens("tpm:key=" + keyId)).isCloseTo(9_300.0, within(1.0));    // TPM corrected up to 700

        admission.lease().release();
        assertThat(raw.opsForZSet().score("conc:key=" + keyId, "req-1")).isNull(); // slot released
    }

    @Test
    void concurrencyDenialKeepsTheRpmAttemptButHoldsNoSlot() {
        RateLimitGateway gateway = gateway();
        UUID keyId = UUID.randomUUID();
        // rpm headroom (100), concurrency 1 (tight): the 2nd request trips concurrency AFTER RPM landed.
        IdentityBundle bundle = keyLimits(keyId, 100, 10_000, new BigDecimal("10.00"), 1);

        Admission first = gateway.admit(bundle, MODEL, TYPE, 500, new BigDecimal("0.50"), "req-A");
        assertThat(first.allowed()).isTrue();
        double rpmAfterFirst = tokens("rpm:key=" + keyId);   // 99

        Admission second = gateway.admit(bundle, MODEL, TYPE, 500, new BigDecimal("0.50"), "req-B");

        assertThat(second.allowed()).isFalse();
        assertThat(second.dimension()).isEqualTo("concurrency");
        // RPM is an attempt counter → the 2nd attempt STICKS (one lower), NOT refunded (retry-storm defense).
        assertThat(tokens("rpm:key=" + keyId)).isCloseTo(rpmAfterFirst - 1, within(0.1));
        // The denied request holds no concurrency slot (only req-A remains) — the reservation isn't leaked.
        assertThat(raw.opsForZSet().zCard("conc:key=" + keyId)).isEqualTo(1L);
        assertThat(raw.opsForZSet().score("conc:key=" + keyId, "req-B")).isNull();
    }

    @Test
    void budgetIsNoLongerAnAdmissionDimension_itMovedToThePerAttemptGate() {
        RateLimitGateway gateway = gateway();
        UUID keyId = UUID.randomUUID();
        // Slice ③ (S4): a tiny budget ($0.0001) that the OLD admit() would have denied against the $0.50
        // estimate now ADMITS — budget is no longer checked up-front (the per-attempt BudgetGate owns it).
        IdentityBundle bundle = keyLimits(keyId, 100, 10_000, new BigDecimal("0.0001"), 10);

        Admission admission = gateway.admit(bundle, MODEL, TYPE, 500, new BigDecimal("0.50"), "req-1");

        assertThat(admission.allowed()).isTrue();                                   // budget NOT an admit concern
        // RPM counted, TPM reserved, concurrency slot HELD — nothing rolled back, because nothing denied.
        assertThat(tokens("rpm:key=" + keyId)).isCloseTo(99.0, within(0.1));        // RPM attempt counted
        assertThat(tokens("tpm:key=" + keyId)).isCloseTo(9_500.0, within(1.0));     // 500 TPM held
        assertThat(raw.opsForZSet().zCard("conc:key=" + keyId)).isEqualTo(1L);      // concurrency slot held
    }

    private double tokens(String scope) {
        return Double.parseDouble((String) raw.opsForHash().get(
                TokenBucketStrategy.bucketKey(new CounterKey(scope, MODEL, TYPE)), "tokens"));
    }

    private static IdentityBundle keyLimits(UUID keyId, int rpm, int tpm, BigDecimal budget, int concurrency) {
        return io.illg.gateway.identity.TestBundles.bundle(keyId, true, null, null, null,
                new Limits(rpm, tpm, budget, concurrency, null),
                Limits.NONE, Limits.NONE, Limits.NONE, Map.of(), List.of());
    }
}
