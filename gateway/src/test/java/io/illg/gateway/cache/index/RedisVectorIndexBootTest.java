package io.illg.gateway.cache.index;

import org.junit.jupiter.api.Test;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.exceptions.JedisConnectionException;
import redis.clients.jedis.exceptions.JedisDataException;
import redis.clients.jedis.search.FTCreateParams;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Boot-time degradation (audit A-1). {@link RedisVectorIndex} creates its RediSearch index in the
 * constructor; a Redis that is reachable but <em>lacks the RediSearch module</em> (so {@code FT.CREATE}
 * is unknown), or that is unreachable, must NOT crash bean creation — the cache invariant is to start
 * degraded / fail-open, never to take the gateway down. Pure Mockito, no real Redis.
 */
class RedisVectorIndexBootTest {

    private static UnifiedJedis jedisThrowing(RuntimeException onCreate) {
        UnifiedJedis jedis = mock(UnifiedJedis.class);
        when(jedis.ftCreate(anyString(), any(FTCreateParams.class), anyList())).thenThrow(onCreate);
        return jedis;
    }

    @Test
    void redisWithoutRediSearchModuleStartsDegradedInsteadOfCrashingBoot() {
        UnifiedJedis jedis = jedisThrowing(
                new JedisDataException("ERR unknown command 'FT.CREATE', with args beginning with: ..."));
        assertThatCode(() -> new RedisVectorIndex(jedis)).doesNotThrowAnyException();
    }

    @Test
    void redisUnreachableAtStartupStartsDegradedInsteadOfCrashingBoot() {
        UnifiedJedis jedis = jedisThrowing(new JedisConnectionException("Failed connecting to host"));
        assertThatCode(() -> new RedisVectorIndex(jedis)).doesNotThrowAnyException();
    }

    @Test
    void aGenuineDataErrorStillPropagates() {
        // Not a missing-module / outage signal → must NOT be swallowed (don't mask real misconfig).
        UnifiedJedis jedis = jedisThrowing(new JedisDataException("ERR something genuinely wrong"));
        assertThatThrownBy(() -> new RedisVectorIndex(jedis)).isInstanceOf(JedisDataException.class);
    }
}
