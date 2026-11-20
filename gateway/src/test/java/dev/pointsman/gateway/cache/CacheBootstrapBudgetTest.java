package dev.pointsman.gateway.cache;

import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.RedisCodec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The cold path gets its own budget, and cannot leak it into the request path.
 *
 * <p>Creating the RediSearch index and setting the eviction policy are one-time boot work that was
 * sharing {@code pointsman.cache.l2.op-timeout-ms} - the 50ms budget that exists so an L2 lookup
 * never delays a request. On a JIT-cold JVM the index creation exceeded it and the gateway warned
 * that Redis was unreachable and L2 was degraded, both false: Redis was fine and the index already
 * existed. It happened twice on an idle host, which ruled out load.
 */
class CacheBootstrapBudgetTest {

    private static final Duration REQUEST_BUDGET = Duration.ofMillis(50);
    private static final Duration BOOTSTRAP_BUDGET = Duration.ofSeconds(5);

    @SuppressWarnings("unchecked")
    private StatefulRedisConnection<String, byte[]> connection = mock(StatefulRedisConnection.class);

    @SuppressWarnings("unchecked")
    private CacheRedisConnection newConnection() {
        RedisClient client = mock(RedisClient.class);
        RedisCommands<String, byte[]> commands = mock(RedisCommands.class);
        when(client.connect(any(RedisCodec.class))).thenReturn(connection);
        when(connection.sync()).thenReturn(commands);
        return new CacheRedisConnection(client, REQUEST_BUDGET, null, null, BOOTSTRAP_BUDGET);
    }

    @Test
    @DisplayName("boot work runs on the bootstrap budget and hands the request budget back")
    void theBootstrapBudgetIsAppliedAndRestored() {
        CacheRedisConnection redis = newConnection();

        Duration[] duringTheWork = new Duration[1];
        when(connection.getTimeout()).thenReturn(BOOTSTRAP_BUDGET);
        String result = redis.runBootstrap(cmd -> {
            duringTheWork[0] = connection.getTimeout();
            return "created";
        });

        assertThat(result).isEqualTo("created");
        assertThat(duringTheWork[0])
                .as("a one-time index creation on a cold JVM must not be held to a lookup's budget")
                .isEqualTo(BOOTSTRAP_BUDGET);

        InOrder order = inOrder(connection);
        order.verify(connection).setTimeout(BOOTSTRAP_BUDGET);   // connect: the eviction CONFIG SET pair
        order.verify(connection).setTimeout(REQUEST_BUDGET);     // and back, before anything serves
        order.verify(connection).setTimeout(BOOTSTRAP_BUDGET);   // the index creation
        order.verify(connection).setTimeout(REQUEST_BUDGET);     // and back again
    }

    @Test
    @DisplayName("a bootstrap call that throws still hands the request budget back")
    void theWidenedWindowCannotOutliveAFailure() {
        CacheRedisConnection redis = newConnection();

        assertThatThrownBy(() -> redis.runBootstrap(cmd -> {
            throw new IllegalStateException("FT.CREATE timed out");
        })).isInstanceOf(IllegalStateException.class);

        InOrder order = inOrder(connection);
        order.verify(connection).setTimeout(BOOTSTRAP_BUDGET);
        order.verify(connection).setTimeout(REQUEST_BUDGET);
        order.verify(connection).setTimeout(BOOTSTRAP_BUDGET);
        order.verify(connection).setTimeout(REQUEST_BUDGET);
    }

    @Test
    @DisplayName("the request path keeps its 50ms: ordinary ops never see the wider budget")
    void ordinaryOpsStayOnTheRequestBudget() {
        CacheRedisConnection redis = newConnection();

        redis.sync();   // the request path's entry point
        redis.sync();   // and again: the connection is reused, never re-widened

        // Connect applies the bootstrap budget once for the eviction config and restores the request
        // budget; nothing reached through sync() widens it again. Counting the calls is the
        // assertion - the wider budget must happen exactly as often as boot work does.
        org.mockito.Mockito.verify(connection, org.mockito.Mockito.times(1)).setTimeout(BOOTSTRAP_BUDGET);
        org.mockito.Mockito.verify(connection, org.mockito.Mockito.times(1)).setTimeout(REQUEST_BUDGET);
    }
}
