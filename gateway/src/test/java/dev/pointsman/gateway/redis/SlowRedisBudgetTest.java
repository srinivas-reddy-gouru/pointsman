package dev.pointsman.gateway.redis;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.routing.ProviderHealthRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M-SLOW-REDIS-BOUNDED: a Redis that accepts connections and never answers must not hold a
 * request.
 *
 * <p><b>The failure this pins is not a dead Redis, and that distinction is the whole point.</b> A
 * dead Redis refuses the connection, the client fails immediately, and every fail-open path in this
 * codebase handles it. A Redis that is alive but hanging - overloaded, swapping, mid-failover -
 * accepts the connection and then says nothing, and the client waits for its command timeout.
 * Lettuce's default is SIXTY SECONDS, and {@code RedisConfig} never overrode it, so the limits
 * engine's reserve, cooldowns, the outbound tallies and the identity L2 lookup all inherited a
 * one-minute budget on the request path.
 *
 * <p>What partly masked it was an accident of pool arithmetic rather than a design: with
 * {@code maxActive=16} and {@code maxWait=100ms}, sixteen requests hung for the full minute and
 * everything after them failed fast on pool exhaustion into the fail-open path. The blast radius
 * was bounded by the pool, not by any deliberate budget, and those sixteen still waited a minute.
 *
 * <p>This test uses a socket that accepts and then reads forever without replying, which is a
 * closer model of the dangerous case than a stopped container. It asserts both halves of what
 * matters: the call comes back inside a bound far below sixty seconds, and the caller degrades to
 * its local path rather than propagating an error.
 */
class SlowRedisBudgetTest {

    private ServerSocket blackHole;
    private Thread accepter;
    private final List<Socket> accepted = new ArrayList<>();
    private volatile boolean running = true;

    @BeforeEach
    void startBlackHole() throws IOException {
        blackHole = new ServerSocket(0);
        accepter = new Thread(() -> {
            while (running) {
                try {
                    // Accept, hold, never write a byte. The client's command sits unanswered.
                    accepted.add(blackHole.accept());
                } catch (IOException closed) {
                    return;
                }
            }
        });
        accepter.setDaemon(true);
        accepter.start();
    }

    @AfterEach
    void stopBlackHole() throws IOException {
        running = false;
        for (Socket s : accepted) {
            try {
                s.close();
            } catch (IOException ignored) {
                // best effort
            }
        }
        blackHole.close();
    }

    private LettuceConnectionFactory factoryPointedAtTheBlackHole(long timeoutMs) {
        RedisProperties props = new RedisProperties(
                true,
                new RedisProperties.Node("localhost", blackHole.getLocalPort(), "", timeoutMs, "standalone", ""),
                new RedisProperties.Node("localhost", blackHole.getLocalPort(), "", timeoutMs, "standalone", ""),
                new RedisProperties.Pool(4, 2, 0, 100));
        LettuceConnectionFactory f = new RedisConfig().counterConnectionFactory(props);
        f.afterPropertiesSet();
        return f;
    }

    @Test
    @DisplayName("M-SLOW-REDIS-BOUNDED: a hanging Redis costs the command budget, not sixty seconds")
    void aHangingRedisIsBounded() {
        LettuceConnectionFactory factory = factoryPointedAtTheBlackHole(250);
        ProviderHealthRegistry registry = new ProviderHealthRegistry(
                new RoutingProperties(List.of(), null, Map.of(), null, null, null, false, Map.of()),
                Optional.of(templateOn(factory)));

        long started = System.currentTimeMillis();
        registry.recordOutbound("hanging-vendor", 100, 0);
        long elapsed = System.currentTimeMillis() - started;

        assertThat(elapsed).as(
                "the call must be bounded by the configured command budget. Before this was set, "
                + "Lettuce's 60-second default applied and a hanging Redis held the request path "
                + "for a minute").isLessThan(10_000L);

        assertThat(registry.getCurrentTpm("hanging-vendor")).as(
                "and it must FAIL OPEN to the instance-local tally rather than propagating - the "
                + "tally is a routing input, never an authorisation").isEqualTo(100L);

        factory.destroy();
    }

    private static org.springframework.data.redis.core.StringRedisTemplate templateOn(
            LettuceConnectionFactory f) {
        var t = new org.springframework.data.redis.core.StringRedisTemplate(f);
        t.afterPropertiesSet();
        return t;
    }
}
