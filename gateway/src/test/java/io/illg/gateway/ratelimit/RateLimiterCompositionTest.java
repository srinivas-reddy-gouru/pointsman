package io.illg.gateway.ratelimit;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The composed multi-scope test: mixed strategies (token bucket at key/user/global, sliding window at
 * org), a 500-request burst that trips the MID-TIER org limit while the others have headroom. It proves
 * the orchestrator rolls back the org-rejected requests' acquires at every OTHER scope — using
 * acquire-time keys, per-strategy release, best-effort — so no scope is left inflated. This is the test
 * that catches the rollback-targeting and leak bugs the per-script tests can't.
 */
class RateLimiterCompositionTest extends AbstractRedisStrategyTest {

    // 24h window → no window-boundary crossing during the test; token-bucket refill is negligible
    // (< 0.1 token) and the sliding window's previous window is empty, so estimate == current count.
    private static final long WINDOW = 86_400_000;
    private static final String MODEL = "gpt-4";
    private static final String TYPE = "chat";

    @Test
    void midTierRejectionRollsBackEveryOtherScopeExactly() throws InterruptedException {
        RateLimiter limiter = new RateLimiter();
        TokenBucketStrategy tb = new TokenBucketStrategy(executor);
        SlidingWindowStrategy sw = new SlidingWindowStrategy(executor);

        String keyScope = uniqueScope();
        String userScope = uniqueScope();
        String orgScope = uniqueScope();
        String globalScope = "global-" + uniqueScope();

        // key/user/global: token bucket with huge headroom (1000). org: sliding window at 50 (the mid-tier
        // that trips). global sits AFTER org in the chain, so it also exercises releasing a scope that
        // acquired *after* the rejector (pipelined) — a leak there would leave it at ~500, not ~950.
        List<ScopeRule> scopes = List.of(
                new ScopeRule("key", new CounterKey(keyScope, MODEL, TYPE), tb, new Limit(1000, WINDOW)),
                new ScopeRule("user", new CounterKey(userScope, MODEL, TYPE), tb, new Limit(1000, WINDOW)),
                new ScopeRule("org", new CounterKey(orgScope, MODEL, TYPE), sw, new Limit(50, WINDOW)),
                new ScopeRule("global", new CounterKey(globalScope, MODEL, TYPE), tb, new Limit(1000, WINDOW)));

        int admitted = countAdmitted(500, i -> limiter.acquire(scopes, 1).allowed());

        // Exactly the org limit passes end-to-end.
        assertThat(admitted).isEqualTo(50);

        // org (sliding) sits exactly at its limit — rejected requests never incremented it.
        long win = System.currentTimeMillis() / WINDOW;
        long orgCount = Long.parseLong(raw.opsForValue().get(
                SlidingWindowStrategy.windowKey(new CounterKey(orgScope, MODEL, TYPE), win)));
        assertThat(orgCount).isEqualTo(50);

        // key/user/global (token bucket) each consumed only the 50 that fully passed; the other 450
        // acquires were refunded → ~950 of 1000 tokens remain. A missing/mis-targeted rollback would
        // leave ~500. global proves the AFTER-rejector scope was released too.
        assertThat(tokensLeft(keyScope)).isCloseTo(950.0, within(1.0));
        assertThat(tokensLeft(userScope)).isCloseTo(950.0, within(1.0));
        assertThat(tokensLeft(globalScope)).isCloseTo(950.0, within(1.0));
    }

    private double tokensLeft(String scope) {
        String bucket = TokenBucketStrategy.bucketKey(new CounterKey(scope, MODEL, TYPE));
        return Double.parseDouble((String) raw.opsForHash().get(bucket, "tokens"));
    }
}
