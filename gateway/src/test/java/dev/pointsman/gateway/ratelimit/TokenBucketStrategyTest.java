package dev.pointsman.gateway.ratelimit;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** Atomicity + capped-refund-release + boundary tests for {@link TokenBucketStrategy} on real Redis. */
class TokenBucketStrategyTest extends AbstractRedisStrategyTest {

    @Test
    void atomicAcquireHoldsExactCapacityUnderConcurrency() throws InterruptedException {
        TokenBucketStrategy tb = new TokenBucketStrategy(executor);
        // capacity 50, a 24h window → refill during the ~1s test is < 0.001 token, so exactly 50 admit.
        Limit limit = new Limit(50, 86_400_000);
        CounterKey key = new CounterKey(uniqueScope(), "gpt-4", "chat");

        int admitted = countAdmitted(500, i -> tb.tryAcquire(key, 1, limit).allowed());

        assertThat(admitted).isEqualTo(50);                                  // no overshoot, no undershoot
        double tokensLeft = Double.parseDouble(
                (String) raw.opsForHash().get(TokenBucketStrategy.bucketKey(key), "tokens"));
        assertThat(tokensLeft).isLessThan(1.0);                              // drained — can't admit another
    }

    @Test
    void releaseRefundsCappedAtCapacityReadingLiveTokensAndLeavesTsUntouched() {
        TokenBucketStrategy tb = new TokenBucketStrategy(executor);
        Limit limit = new Limit(50, 86_400_000);
        CounterKey key = new CounterKey(uniqueScope(), "gpt-4", "chat");
        String bucket = TokenBucketStrategy.bucketKey(key);

        Acquisition acq = tb.tryAcquire(key, 1, limit);                    // 50 → 49, ts := now
        String tsAfterAcquire = (String) raw.opsForHash().get(bucket, "ts");
        raw.opsForHash().put(bucket, "tokens", "50.000000");              // simulate the bucket refilling to full

        tb.release(acq);                                                  // refund 1 onto LIVE 50 → min(50, 51) = 50

        double tokens = Double.parseDouble((String) raw.opsForHash().get(bucket, "tokens"));
        assertThat(tokens).isEqualTo(50.0);                               // capped — read live 50, not remembered 49
        assertThat((String) raw.opsForHash().get(bucket, "ts")).isEqualTo(tsAfterAcquire);   // ts untouched
    }

    @Test
    void releaseOnExpiredBucketIsNoOp() {
        TokenBucketStrategy tb = new TokenBucketStrategy(executor);
        String ghostKey = "rl:tb:" + uniqueScope() + ":gpt-4:chat";       // never acquired → key absent
        Acquisition expired = Acquisition.acquired(List.of(ghostKey), 10, 50, 0);

        tb.release(expired);                                              // refund on a non-existent bucket

        assertThat(raw.hasKey(ghostKey)).isFalse();                       // no-op — no key created
    }

    @Test
    void adjustConsumesMoreWhenActualExceedsEstimate() {
        TokenBucketStrategy tb = new TokenBucketStrategy(executor);
        Limit limit = new Limit(1000, 86_400_000);
        CounterKey key = new CounterKey(uniqueScope(), "gpt-4", "chat");
        String bucket = TokenBucketStrategy.bucketKey(key);

        Acquisition acq = tb.tryAcquire(key, 500, limit);                 // estimate 500 → 500 left
        tb.adjust(acq, 700);                                              // real 700 → consume 200 more → 300

        assertThat(tokens(bucket)).isCloseTo(300.0, within(1.0));
    }

    @Test
    void adjustRefundsWhenActualBelowEstimate() {
        TokenBucketStrategy tb = new TokenBucketStrategy(executor);
        Limit limit = new Limit(1000, 86_400_000);
        CounterKey key = new CounterKey(uniqueScope(), "gpt-4", "chat");
        String bucket = TokenBucketStrategy.bucketKey(key);

        Acquisition acq = tb.tryAcquire(key, 500, limit);                 // estimate 500 → 500 left
        tb.adjust(acq, 300);                                              // real 300 → refund 200 → 700

        assertThat(tokens(bucket)).isCloseTo(700.0, within(1.0));
    }

    private double tokens(String bucket) {
        return Double.parseDouble((String) raw.opsForHash().get(bucket, "tokens"));
    }
}
