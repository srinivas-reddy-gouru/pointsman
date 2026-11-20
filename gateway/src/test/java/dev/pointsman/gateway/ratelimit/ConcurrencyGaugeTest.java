package dev.pointsman.gateway.ratelimit;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Atomicity + release + the sorted-set boundary cases for {@link ConcurrencyGauge} on real Redis: a live
 * entry surviving a quiet period (not evicted before {@code maxDuration}) and a crashed-instance leak
 * being reclaimed without resetting live entries.
 */
class ConcurrencyGaugeTest extends AbstractRedisStrategyTest {

    private static final long MAX_DURATION_MS = 600_000;   // 10 min, > the 5-min SSE timeout

    @Test
    void atomicAdmitHoldsExactLimitUnderConcurrency() throws InterruptedException {
        ConcurrencyGauge gauge = new ConcurrencyGauge(executor, MAX_DURATION_MS);
        String scope = uniqueScope();

        int admitted = countAdmitted(500, i -> gauge.admit(scope, 50, "req-" + i));

        assertThat(admitted).isEqualTo(50);
        assertThat(raw.opsForZSet().zCard(ConcurrencyGauge.gaugeKey(scope))).isEqualTo(50L);
    }

    @Test
    void releaseRemovesExactlyTheRightMember() {
        ConcurrencyGauge gauge = new ConcurrencyGauge(executor, MAX_DURATION_MS);
        String scope = uniqueScope();
        String zkey = ConcurrencyGauge.gaugeKey(scope);
        gauge.admit(scope, 50, "req-A");
        gauge.admit(scope, 50, "req-B");

        gauge.release(scope, "req-A");

        assertThat(raw.opsForZSet().score(zkey, "req-A")).isNull();          // released
        assertThat(raw.opsForZSet().score(zkey, "req-B")).isNotNull();       // untouched
        assertThat(raw.opsForZSet().zCard(zkey)).isEqualTo(1L);
    }

    @Test
    void liveEntrySurvivesAQuietPeriodWithoutEviction() throws InterruptedException {
        ConcurrencyGauge gauge = new ConcurrencyGauge(executor, MAX_DURATION_MS);
        String scope = uniqueScope();
        String zkey = ConcurrencyGauge.gaugeKey(scope);
        gauge.admit(scope, 50, "req-long");                                  // a long-lived in-flight request

        Thread.sleep(300);                                                   // quiet: no releases, no admits

        gauge.admit(scope, 50, "req-2");   // runs ZREMRANGEBYSCORE; req-long is only 300ms old, ≪ maxDuration
        assertThat(raw.opsForZSet().score(zkey, "req-long")).isNotNull();    // survived — not evicted
        assertThat(raw.opsForZSet().zCard(zkey)).isEqualTo(2L);
    }

    @Test
    void crashedInstanceLeakIsReclaimedWithoutResettingLiveEntries() {
        ConcurrencyGauge gauge = new ConcurrencyGauge(executor, MAX_DURATION_MS);
        String scope = uniqueScope();
        String zkey = ConcurrencyGauge.gaugeKey(scope);
        long now = System.currentTimeMillis();
        // A leak: an in-flight slot whose release never ran, older than maxDuration. Plus a genuinely-live one.
        raw.opsForZSet().add(zkey, "req-crashed", now - MAX_DURATION_MS - 1000);
        raw.opsForZSet().add(zkey, "req-live", now - 1000);

        gauge.admit(scope, 50, "req-new");                                   // triggers eviction

        assertThat(raw.opsForZSet().score(zkey, "req-crashed")).isNull();    // leak reclaimed
        assertThat(raw.opsForZSet().score(zkey, "req-live")).isNotNull();    // live entry NOT reset
        assertThat(raw.opsForZSet().score(zkey, "req-new")).isNotNull();
    }
}
