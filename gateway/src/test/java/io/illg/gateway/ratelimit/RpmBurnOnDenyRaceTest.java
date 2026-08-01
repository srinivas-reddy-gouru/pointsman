package io.illg.gateway.ratelimit;

import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.identity.IdentityBundle.Limits;
import io.illg.gateway.identity.TestBundles;
import io.illg.gateway.testkit.ConcurrencyHarness;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * N-3 (2c-tail, CONCURRENCY) — the anti-retry-storm guarantee: an RPM increment <b>STICKS</b> even when a
 * downstream dimension denies, so a burst of rejected attempts still burns RPM (otherwise every rejected
 * attempt would refund and a client would get unlimited attempts). And the reservations that WERE held
 * (concurrency slot, TPM reserve) return to baseline — no leak.
 *
 * <p>Already-correct by design (GUARD, not fix): in {@link RateLimitGateway#admit}, {@code rpmHold} is
 * <b>never pushed to the rollback deque</b> — only the concurrency slot and TPM reserve are, so a denial
 * releases those but never the RPM count.
 *
 * <p><b>Phase-0 nuance (Slice ③ / S4):</b> budget enforcement moved OUT of {@code admit()} into the
 * ladder's per-attempt {@code BudgetGate} (the 402 money-stop). So {@code admit} composes RPM →
 * concurrency → TPM only, and its real downstream denial is <b>concurrency</b> — used here to race the
 * RPM-stick property. The end-to-end "a 402'd request burns RPM and releases concurrency/TPM" holds
 * because {@code admit} burns RPM (sticks) and the controller releases the LEASE on the ladder's 402
 * (the second test).
 *
 * <p><b>Deterministic (no sleeps):</b> the {@link ConcurrencyHarness} barrier fires all N admits at once.
 *
 * <p><b>Mutation (flip-to-red):</b> push {@code rpmHold::release} onto the rollback deque in {@code admit}
 * → a denial refunds RPM → only the winner's RPM sticks → the stick assertion reddens.
 */
class RpmBurnOnDenyRaceTest extends AbstractRedisStrategyTest {

    private static final String MODEL = "gpt-4";
    private static final String TYPE = "chat";
    private static final BudgetOracle LEDGER_UNDER = (b, m, c) -> true;

    /**
     * Ruling W — a FROZEN TestClock is injected into every strategy and the gauge, so inter-admit
     * refill is EXACTLY zero and every token assertion below is exact equality, not a tolerance.
     * (The flake this fixes: the system-clock ctor let each admit's Lua refill (now_i − last) × rate
     * across the ~25ms barrier spread — ±2.0 at the 24h-window rate ≈ ~17ms of allowed skew, blown
     * under load. The refill clock is the JVM's, passed INTO the Lua — the Budget*RaceTest siblings
     * already used this exact idiom; this test was the one in the package that skipped it.)
     *
     * <p><b>Deliberately NOT exercised here: refill.</b> This test pins race semantics under
     * concurrent admits — the author's 24h window already tried to remove refill from the picture;
     * the frozen clock completes that intent. If refill-under-concurrency ever wants pinning, it
     * needs its own test with a deliberately ADVANCING TestClock.
     */
    private RateLimitGateway gateway() {
        java.time.Clock frozen = io.illg.gateway.testkit.TestClock.atEpochMillis(1_000_000);
        RateLimiter limiter = new RateLimiter();
        RateLimitStrategyRegistry registry = new RateLimitStrategyRegistry(
                List.of(new TokenBucketStrategy(executor, frozen), new FixedWindowStrategy(executor, frozen),
                        new SlidingWindowStrategy(executor, frozen)),
                "token-bucket");
        RateLimitProperties props = new RateLimitProperties();
        props.setRpmWindowMillis(86_400_000);   // 24h — belt-and-braces with the frozen clock
        props.setTpmWindowMillis(86_400_000);
        return new RateLimitGateway(
                new RpmDimension(limiter, registry, props),
                new ConcurrencyDimension(new ConcurrencyGauge(executor, 600_000,
                        io.illg.gateway.testkit.TestClock.atEpochMillis(1_000_000)), props),
                new TpmDimension(limiter, registry, props),
                new BudgetDimension(limiter, registry, props, LEDGER_UNDER));
    }

    /** RPM sticks for EVERY concurrent attempt even though all-but-one deny at concurrency. */
    @Test
    void everyConcurrentAttemptBurnsRpmEvenWhenConcurrencyDeniesMost() {
        RateLimitGateway gateway = gateway();
        int callers = 50;
        int rpmLimit = 500;

        for (int iter = 0; iter < 5; iter++) {   // 5 × 50-way barrier races
            final int it = iter;
            UUID keyId = UUID.randomUUID();
            // RPM + TPM headroom, concurrency TIGHT (1): every attempt lands its RPM, then all-but-one
            // trip concurrency AFTER the RPM increment.
            IdentityBundle bundle = keyLimits(keyId, rpmLimit, 10_000_000, new BigDecimal("100.00"), 1);

            ConcurrencyHarness.Results<Boolean> race = ConcurrencyHarness.race(callers,
                    i -> gateway.admit(bundle, 100,
                            new BigDecimal("0.001"), "req-" + it + "-" + i).allowed());

            assertThat(race.failures()).as("iter %d: no admit crashed", it).isEmpty();
            assertThat(race.results().stream().filter(Boolean::booleanValue).count())
                    .as("iter %d: exactly one wins the single concurrency slot", it).isEqualTo(1L);
            // THE STICK: all `callers` attempts consumed an RPM token — none refunded despite the denials.
            assertThat(tokens("rpm:key=" + keyId))
                    .as("iter %d: RPM burned for EVERY attempt (the retry-storm defense), not just the winner",
                            it)
                    .isEqualTo((double) (rpmLimit - callers));   // EXACT — frozen clock, zero refill (a refund would move it by ~49)
            // NO LEAK: the denied attempts hold no concurrency slot — exactly the one winner remains.
            Long held = raw.opsForZSet().zCard("conc:key=" + keyId);
            assertThat(held).as("iter %d: only the winner holds a concurrency slot — 49 denials leaked none",
                    it).isEqualTo(1L);
        }
    }

    /** The 402 terminal (lease release) returns concurrency + TPM to baseline; RPM stays burned. */
    @Test
    void aReleasedLeaseReturnsConcurrencyAndTpmToBaselineButRpmStaysBurned() {
        RateLimitGateway gateway = gateway();
        int callers = 40;
        UUID keyId = UUID.randomUUID();
        // All dimensions have headroom → every admit succeeds and holds a lease (slot + TPM reserve).
        IdentityBundle bundle = keyLimits(keyId, 500, 10_000_000, new BigDecimal("100.00"), 100);

        ConcurrencyHarness.Results<RateLimitLease> race = ConcurrencyHarness.race(callers, i -> {
            Admission a = gateway.admit(bundle, 1_000, new BigDecimal("0.001"),
                    "lease-" + i);
            return a.allowed() ? a.lease() : null;
        });
        assertThat(race.failures()).isEmpty();
        assertThat(tokens("rpm:key=" + keyId)).as("RPM burned once per admit").isEqualTo(500.0 - callers);
        assertThat(raw.opsForZSet().zCard("conc:key=" + keyId)).isEqualTo((long) callers);   // all held
        double tpmAfterAdmit = tokens("tpm:key=" + keyId);
        assertThat(tpmAfterAdmit).as("TPM reserved (1000 each)")
                .isEqualTo(10_000_000.0 - callers * 1_000.0);   // EXACT — frozen clock, zero refill

        // The ladder 402s / the request ends → the controller's terminal path reconciles to ZERO usage
        // (no provider call happened) which refunds the TPM reserve, then releases the concurrency slot.
        race.results().stream().filter(l -> l != null).forEach(lease -> {
            lease.reconcile(0, BigDecimal.ZERO);
            lease.release();
        });

        assertThat(raw.opsForZSet().zCard("conc:key=" + keyId))
                .as("every concurrency slot released — back to baseline, no leak").isEqualTo(0L);
        assertThat(tokens("tpm:key=" + keyId))
                .as("every TPM reserve released — back to baseline, no leak").isEqualTo(10_000_000.0);
        assertThat(tokens("rpm:key=" + keyId))
                .as("RPM stays burned across the release — the attempt count is permanent")
                .isEqualTo(500.0 - callers);
    }

    private static IdentityBundle keyLimits(UUID keyId, int rpm, int tpm, BigDecimal budget, int concurrency) {
        return TestBundles.bundle(keyId, true, null, null, null, new Limits(rpm, tpm, budget, concurrency), Limits.NONE, Limits.NONE, Limits.NONE, List.of());
    }

    private double tokens(String scope) {
        return Double.parseDouble((String) raw.opsForHash().get(
                TokenBucketStrategy.bucketKey(new CounterKey(scope, CounterKey.UNQUALIFIED, CounterKey.UNQUALIFIED)), "tokens"));
    }
}
