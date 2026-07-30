package io.illg.gateway.ratelimit;

import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.identity.IdentityBundle.Limits;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link ConcurrencyDimension}: a slot held for the request lifetime, released on the error path and
 * idempotently, first-over-wins rollback across scopes, and fail-OPEN on a store outage.
 */
class ConcurrencyDimensionTest extends AbstractRedisStrategyTest {

    @Test
    void admitHoldsTheSlotAndReleaseFreesIt() {
        ConcurrencyDimension dim = new ConcurrencyDimension(new ConcurrencyGauge(executor, 600_000), new RateLimitProperties());
        UUID keyId = UUID.randomUUID();

        ConcurrencySlot slot = dim.admit(keyConc(keyId, 5), "gpt-4", "chat", "req-1");

        assertThat(slot.allowed()).isTrue();
        assertThat(raw.opsForZSet().score("conc:key=" + keyId, "req-1")).isNotNull();   // held
        slot.release();
        assertThat(raw.opsForZSet().score("conc:key=" + keyId, "req-1")).isNull();       // freed
    }

    /**
     * Lying-control pin: the ENGINE-GLOBAL concurrency ceiling actually denies admission.
     * It was bound, and LimitClamp clamped every tenant write against it, while this dimension
     * built no global scope - so the operator set a platform cap and the data plane ignored it.
     * The key holds 5, the platform holds 1: the second request must be denied BY THE GLOBAL
     * scope, which per-level ceilings alone could never do.
     * Mutation: drop addGlobalConc's call and this reddens.
     */
    @Test
    void globalCeilingDeniesAdmissionRegardlessOfPerLevelCeilings() {
        RateLimitProperties props = new RateLimitProperties();
        props.setGlobalConcurrency(1L);
        ConcurrencyDimension dim = new ConcurrencyDimension(new ConcurrencyGauge(executor, 600_000), props);

        ConcurrencySlot first = dim.admit(keyConc(UUID.randomUUID(), 5), "gpt-4", "chat", "req-g1");
        assertThat(first.allowed()).as("first request fits the platform ceiling of 1").isTrue();

        ConcurrencySlot second = dim.admit(keyConc(UUID.randomUUID(), 5), "gpt-4", "chat", "req-g2");
        assertThat(second.allowed())
                .as("a DIFFERENT key, well inside its own ceiling of 5, is denied by the platform ceiling")
                .isFalse();

        first.release();
        ConcurrencySlot third = dim.admit(keyConc(UUID.randomUUID(), 5), "gpt-4", "chat", "req-g3");
        assertThat(third.allowed()).as("the platform slot is reusable once freed").isTrue();
        third.release();
    }

    /** An unset ceiling adds no counter - the guard that keeps this fix free for everyone else. */
    @Test
    void unsetGlobalCeilingAddsNoScope() {
        ConcurrencyDimension dim = new ConcurrencyDimension(new ConcurrencyGauge(executor, 600_000),
                new RateLimitProperties());
        UUID keyId = UUID.randomUUID();
        ConcurrencySlot slot = dim.admit(keyConc(keyId, 5), "gpt-4", "chat", "req-nog");
        assertThat(slot.allowed()).isTrue();
        assertThat(raw.opsForZSet().score("conc:global", "req-nog"))
                .as("no global counter exists when the ceiling is unset").isNull();
        slot.release();
    }

    @Test
    void slotIsReleasedOnTheErrorPathAndReleaseIsIdempotent() {
        ConcurrencyDimension dim = new ConcurrencyDimension(new ConcurrencyGauge(executor, 600_000), new RateLimitProperties());
        UUID keyId = UUID.randomUUID();
        ConcurrencySlot slot = dim.admit(keyConc(keyId, 5), "gpt-4", "chat", "req-err");

        try {
            throw new RuntimeException("provider call blew up");
        } catch (RuntimeException ignored) {
            // handled elsewhere
        } finally {
            slot.release();   // primary release path — runs on error, not just success
        }
        slot.release();       // a second call (e.g. a stream doFinally after a finally) is a harmless no-op

        assertThat(raw.opsForZSet().zCard("conc:key=" + keyId)).isEqualTo(0L);
    }

    @Test
    void firstOverWinsRollsBackTheEarlierScopeWhenAMidScopeIsFull() {
        ConcurrencyDimension dim = new ConcurrencyDimension(new ConcurrencyGauge(executor, 600_000), new RateLimitProperties());
        UUID keyId = UUID.randomUUID();
        UUID orgId = UUID.randomUUID();
        // key concurrency 5 (headroom), org concurrency 1 (the mid-scope that fills).
        IdentityBundle bundle = io.illg.gateway.identity.TestBundles.bundle(keyId, true, orgId, null, null, conc(5), Limits.NONE, Limits.NONE, conc(1), List.of());

        ConcurrencySlot a = dim.admit(bundle, "gpt-4", "chat", "reqA");   // fills org (limit 1)
        ConcurrencySlot b = dim.admit(bundle, "gpt-4", "chat", "reqB");   // org full → key admit rolled back

        assertThat(a.allowed()).isTrue();
        assertThat(b.allowed()).isFalse();
        assertThat(b.rejectedScope()).isEqualTo("org");
        assertThat(raw.opsForZSet().score("conc:key=" + keyId, "reqB")).isNull();   // rolled back at key
        assertThat(raw.opsForZSet().zCard("conc:key=" + keyId)).isEqualTo(1L);      // only reqA holds a key slot
    }

    @Test
    void failsOpenWhenTheGaugeStoreIsDown() {
        ConcurrencyGauge throwingGauge = new ConcurrencyGauge(executor, 600_000) {
            @Override
            public boolean admit(String scope, long limit, String requestId) {
                throw new RuntimeException("simulated store outage");
            }
        };
        ConcurrencyDimension dim = new ConcurrencyDimension(throwingGauge, new RateLimitProperties());

        ConcurrencySlot slot = dim.admit(keyConc(UUID.randomUUID(), 5), "gpt-4", "chat", "req-1");

        assertThat(slot.allowed()).isTrue();   // store down → fail OPEN
    }

    private static IdentityBundle keyConc(UUID keyId, int concurrency) {
        return io.illg.gateway.identity.TestBundles.bundle(keyId, true, null, null, null, conc(concurrency), Limits.NONE, Limits.NONE, Limits.NONE, List.of());
    }

    private static Limits conc(int concurrency) {
        return new Limits(null, null, null, concurrency);
    }
}
