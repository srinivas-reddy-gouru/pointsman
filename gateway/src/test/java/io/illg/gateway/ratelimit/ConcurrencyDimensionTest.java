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
        ConcurrencyDimension dim = new ConcurrencyDimension(new ConcurrencyGauge(executor, 600_000));
        UUID keyId = UUID.randomUUID();

        ConcurrencySlot slot = dim.admit(keyConc(keyId, 5), "gpt-4", "chat", "req-1");

        assertThat(slot.allowed()).isTrue();
        assertThat(raw.opsForZSet().score("conc:key=" + keyId, "req-1")).isNotNull();   // held
        slot.release();
        assertThat(raw.opsForZSet().score("conc:key=" + keyId, "req-1")).isNull();       // freed
    }

    @Test
    void slotIsReleasedOnTheErrorPathAndReleaseIsIdempotent() {
        ConcurrencyDimension dim = new ConcurrencyDimension(new ConcurrencyGauge(executor, 600_000));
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
        ConcurrencyDimension dim = new ConcurrencyDimension(new ConcurrencyGauge(executor, 600_000));
        UUID keyId = UUID.randomUUID();
        UUID orgId = UUID.randomUUID();
        // key concurrency 5 (headroom), org concurrency 1 (the mid-scope that fills).
        IdentityBundle bundle = io.illg.gateway.identity.TestBundles.bundle(keyId, true, orgId, null, null,
                conc(5), Limits.NONE, Limits.NONE, conc(1), Map.of(), List.of());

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
        ConcurrencyDimension dim = new ConcurrencyDimension(throwingGauge);

        ConcurrencySlot slot = dim.admit(keyConc(UUID.randomUUID(), 5), "gpt-4", "chat", "req-1");

        assertThat(slot.allowed()).isTrue();   // store down → fail OPEN
    }

    private static IdentityBundle keyConc(UUID keyId, int concurrency) {
        return io.illg.gateway.identity.TestBundles.bundle(keyId, true, null, null, null,
                conc(concurrency), Limits.NONE, Limits.NONE, Limits.NONE, Map.of(), List.of());
    }

    private static Limits conc(int concurrency) {
        return new Limits(null, null, null, concurrency, null);
    }
}
