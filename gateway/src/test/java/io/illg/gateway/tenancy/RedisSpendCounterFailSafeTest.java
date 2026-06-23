package io.illg.gateway.tenancy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.UnifiedJedis;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link RedisSpendCounter} fail-safe behaviour: when Redis is unreachable, budgets must degrade to the
 * exact ledger read and increments must be swallowed — a Redis outage can never break a request
 * (architectural invariant: accounting failures are non-fatal).
 *
 * <p>Points a client at a closed port so the first command fails with a connection error; needs no
 * running Redis and therefore always executes (unlike {@link RedisSpendCounterTest}).
 */
class RedisSpendCounterFailSafeTest {

    private static final Instant WINDOW = Instant.parse("2026-06-01T00:00:00Z");

    // 127.0.0.1:63999 — nothing listens, so the first Redis command fails fast with a connection error.
    private final UnifiedJedis deadJedis = new JedisPooled("127.0.0.1", 63999);
    private final SpendCounter ledger = mock(SpendCounter.class);
    private final RedisSpendCounter counter = new RedisSpendCounter(deadJedis, ledger, 3600);

    @AfterEach
    void close() {
        deadJedis.close();
    }

    @Test
    void readFallsBackToTheExactLedgerWhenRedisIsDown() {
        when(ledger.spent(any())).thenReturn(new BigDecimal("42"));
        assertThat(counter.spent(SpendScope.instance(WINDOW))).isEqualByComparingTo("42");
    }

    @Test
    void incrementIsSwallowedWhenRedisIsDown() {
        assertThatCode(() -> counter.record(List.of(SpendScope.instance(WINDOW)), new BigDecimal("5")))
                .doesNotThrowAnyException();
    }
}
