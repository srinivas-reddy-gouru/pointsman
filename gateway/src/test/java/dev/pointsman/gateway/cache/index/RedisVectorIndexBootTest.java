package dev.pointsman.gateway.cache.index;

import dev.pointsman.gateway.cache.CacheRedisConnection;
import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisConnectionException;
import io.lettuce.core.api.sync.RedisCommands;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Boot-time degradation contract: a Redis that lacks the RediSearch module (FT.CREATE is unknown),
 * or that is unreachable, must NOT crash bean creation — the cache invariant is to start
 * degraded / fail-open, never to take the gateway down. Pure Mockito, no real Redis.
 */
class RedisVectorIndexBootTest {

    @SuppressWarnings("unchecked")
    private static CacheRedisConnection redisThrowing(RuntimeException onCreate) {
        RedisCommands<String, byte[]> commands = mock(RedisCommands.class);
        when(commands.ftCreate(anyString(), any(), anyList())).thenThrow(onCreate);
        CacheRedisConnection holder = mock(CacheRedisConnection.class);
        when(holder.sync()).thenReturn(commands);
        // The index creation runs through runBootstrap (its own cold-path budget), so the fixture
        // has to RUN the work rather than let a mock return null: without this the ftCreate never
        // fires and every assertion here passes vacuously, which is how a mocked seam turns three
        // degradation pins into three tests of nothing.
        when(holder.runBootstrap(any())).thenAnswer(invocation -> {
            java.util.function.Function<RedisCommands<String, byte[]>, Object> work =
                    invocation.getArgument(0);
            return work.apply(commands);
        });
        when(holder.bootstrapTimeout()).thenReturn(java.time.Duration.ofSeconds(5));
        return holder;
    }

    @Test
    void redisWithoutRediSearchModuleStartsDegradedInsteadOfCrashingBoot() {
        CacheRedisConnection redis = redisThrowing(new RedisCommandExecutionException(
                "ERR unknown command 'FT.CREATE', with args beginning with: ..."));
        assertThatCode(() -> new RedisVectorIndex(redis)).doesNotThrowAnyException();
    }

    @Test
    void redisUnreachableAtStartupStartsDegradedInsteadOfCrashingBoot() {
        CacheRedisConnection redis = redisThrowing(
                new RedisConnectionException("Unable to connect to 127.0.0.1"));
        assertThatCode(() -> new RedisVectorIndex(redis)).doesNotThrowAnyException();
    }

    @Test
    void aGenuineDataErrorStillPropagates() {
        // Not a missing-module / outage signal → must NOT be swallowed (don't mask real misconfig).
        CacheRedisConnection redis = redisThrowing(
                new RedisCommandExecutionException("ERR something genuinely wrong"));
        assertThatThrownBy(() -> new RedisVectorIndex(redis))
                .isInstanceOf(RedisCommandExecutionException.class);
    }
}
