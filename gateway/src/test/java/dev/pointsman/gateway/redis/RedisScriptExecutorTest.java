package dev.pointsman.gateway.redis;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.script.RedisScript;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Proves the Redis + Lua mechanism is genuinely atomic against a real Redis (Testcontainers) — the
 * property every rate-limit strategy depends on. The strategy-specific scripts (token bucket / sliding /
 * fixed) and their tests land in Step 4; this validates the foundation: EVALSHA execution and
 * read-decide-write atomicity under concurrent virtual threads. Skips gracefully without Docker.
 */
@Testcontainers(disabledWithoutDocker = true)
class RedisScriptExecutorTest {

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private LettuceConnectionFactory factory;
    private RedisScriptExecutor executor;

    @BeforeEach
    void setUp() {
        factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        factory.afterPropertiesSet();
        factory.start();
        executor = new RedisScriptExecutor(factory);
    }

    @AfterEach
    void tearDown() {
        factory.destroy();
    }

    @Test
    void runsLuaAndReturnsResult() {
        RedisScript<Long> incr = RedisScript.of("return redis.call('INCR', KEYS[1])", Long.class);
        assertThat(executor.evalLong(incr, List.of("k"))).isEqualTo(1L);
        assertThat(executor.evalLong(incr, List.of("k"))).isEqualTo(2L);
    }

    @Test
    void atomicAdmitHoldsExactLimitUnderConcurrency() throws InterruptedException {
        // Atomic "INCR; if over limit roll back and deny" — the essence of a hard counter. If execution
        // weren't atomic, concurrent callers could both read an under-limit value and both be admitted,
        // overshooting. Exactly `limit` admits across `callers` proves single-threaded script atomicity.
        RedisScript<Long> admit = RedisScript.of(
                "local v = redis.call('INCR', KEYS[1]) "
              + "if v > tonumber(ARGV[1]) then redis.call('DECR', KEYS[1]) return 0 else return 1 end",
                Long.class);

        int limit = 50;
        int callers = 500;
        AtomicInteger admitted = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(callers);

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < callers; i++) {
                pool.submit(() -> {
                    try {
                        if (executor.evalLong(admit, List.of("rl"), String.valueOf(limit)) == 1L) {
                            admitted.incrementAndGet();
                        }
                    } finally {
                        done.countDown();
                    }
                });
            }
            done.await();
        }

        assertThat(admitted.get()).isEqualTo(limit);   // no overshoot — atomicity holds
        RedisScript<Long> get = RedisScript.of("return redis.call('GET', KEYS[1])", Long.class);
        assertThat(executor.evalLong(get, List.of("rl"))).isEqualTo((long) limit);
    }
}
