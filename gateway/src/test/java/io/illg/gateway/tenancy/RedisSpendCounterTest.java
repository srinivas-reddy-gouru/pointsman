package io.illg.gateway.tenancy;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.UnifiedJedis;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies {@link RedisSpendCounter} against a real Redis — the shared atomic counter that makes
 * budgets fast <em>and</em> exact <em>and</em> correct across instances.
 *
 * <h2>Running it</h2>
 * <p>Connects to {@code ILLG_TEST_REDIS} (default {@code localhost:6380}) and <em>skips</em> when none
 * is reachable, so the default {@code ./mvnw test} suite needs no Redis (same idiom as
 * {@code RedisVectorIndexTest}). Start one with:
 * <pre>docker run -d --name illg-redis-test -p 6380:6379 redis/redis-stack:latest</pre>
 *
 * <p>The {@code ledger} here is a mock standing in for the exact DB source the counter seeds cold keys
 * from; the assertions exercise the real Redis GET / SET NX / INCRBYFLOAT / EVAL semantics.
 */
class RedisSpendCounterTest {

    private static final Instant JUNE = Instant.parse("2026-06-01T00:00:00Z");
    private static final Instant JULY = Instant.parse("2026-07-01T00:00:00Z");
    private static final long TTL = 3600;

    private static UnifiedJedis jedis;
    private SpendCounter ledger;            // mock: the exact DB total a cold key seeds from
    private RedisSpendCounter counter;

    @BeforeAll
    static void connect() {
        String hostPort = System.getenv().getOrDefault("ILLG_TEST_REDIS", "localhost:6380");
        String[] hp = hostPort.split(":");
        UnifiedJedis candidate = null;
        try {
            candidate = new JedisPooled(hp[0], Integer.parseInt(hp[1]));
            candidate.ping();
        } catch (Exception e) {
            if (candidate != null) {
                candidate.close();
            }
            candidate = null;
        }
        jedis = candidate;
        assumeTrue(jedis != null, "No Redis reachable at ILLG_TEST_REDIS (default localhost:6380) — skipping");
    }

    @AfterAll
    static void disconnect() {
        if (jedis != null) {
            jedis.close();
        }
    }

    @BeforeEach
    void fresh() {
        jedis.flushAll();
        ledger = mock(SpendCounter.class);
        when(ledger.spent(any())).thenReturn(BigDecimal.ZERO);   // default: nothing pre-existing
        counter = new RedisSpendCounter(jedis, ledger, TTL);
    }

    @Test
    void readSeedsAColdKeyFromTheLedgerThenServesFromRedis() {
        SpendScope scope = SpendScope.instance(JUNE);
        when(ledger.spent(scope)).thenReturn(new BigDecimal("20"));

        assertThat(counter.spent(scope)).isEqualByComparingTo("20");   // seeded from the ledger

        // The key now exists: a second read comes from Redis, NOT a re-seed (even if the ledger drifts).
        when(ledger.spent(scope)).thenReturn(new BigDecimal("999"));
        assertThat(counter.spent(scope)).isEqualByComparingTo("20");
    }

    @Test
    void coldIncrementSeedsFromLedgerSoPriorSpendIsCounted() {
        SpendScope scope = SpendScope.model("gpt-5.5", JUNE);
        when(ledger.spent(scope)).thenReturn(new BigDecimal("30"));    // $30 already spent this window

        counter.record(List.of(scope), new BigDecimal("5"));           // cold key → seed 30, then +5

        assertThat(counter.spent(scope)).isEqualByComparingTo("35");
    }

    @Test
    void incrementsAreLiveSoThereIsNoOvershootWindow() {
        SpendScope scope = SpendScope.model("gpt-5.5", JUNE);          // ledger 0 (default)

        counter.record(List.of(scope), new BigDecimal("5"));          // cold: 0 + 5
        counter.record(List.of(scope), new BigDecimal("5"));          // hot:  5 + 5
        counter.record(List.of(scope), new BigDecimal("2.5"));        // hot: 10 + 2.5

        // Every increment is visible immediately — a budget check never reads a stale value.
        assertThat(counter.spent(scope)).isEqualByComparingTo("12.5");
    }

    @Test
    void eachWindowIsAnIndependentCounterSoBudgetsResetOnRollover() {
        SpendScope june = SpendScope.model("gpt-5.5", JUNE);
        SpendScope july = SpendScope.model("gpt-5.5", JULY);

        counter.record(List.of(june), new BigDecimal("50"));

        assertThat(counter.spent(june)).isEqualByComparingTo("50");
        assertThat(counter.spent(july)).isEqualByComparingTo("0");    // new window = brand-new key
    }

    @Test
    void differentScopesDoNotShareACounter() {
        SpendScope model = SpendScope.model("gpt-5.5", JUNE);
        SpendScope instance = SpendScope.instance(JUNE);

        counter.record(List.of(model), new BigDecimal("7"));

        assertThat(counter.spent(model)).isEqualByComparingTo("7");
        assertThat(counter.spent(instance)).isEqualByComparingTo("0");
    }

    @Test
    void recordAdvancesEveryProvidedScopeAtOnce() {
        SpendScope a = SpendScope.model("gpt-5.5", JUNE);
        SpendScope b = SpendScope.instance(JUNE);

        counter.record(List.of(a, b), new BigDecimal("3"));

        assertThat(counter.spent(a)).isEqualByComparingTo("3");
        assertThat(counter.spent(b)).isEqualByComparingTo("3");
    }

    @Test
    void zeroCostDrawsDownNothing() {
        SpendScope scope = SpendScope.instance(JUNE);
        counter.record(List.of(scope), BigDecimal.ZERO);
        assertThat(counter.spent(scope)).isEqualByComparingTo("0");   // no key created, seeds fresh
    }
}
