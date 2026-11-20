package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.redis.RedisScriptExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntPredicate;

/**
 * Shared setup for the Lua rate-limit strategy tests: one Testcontainers Redis (shared across the
 * subclasses), a {@link RedisScriptExecutor} + a raw {@link StringRedisTemplate} for asserting final
 * state, and a helper to drive genuinely-parallel virtual-thread load. Skips gracefully without Docker.
 */
@Testcontainers(disabledWithoutDocker = true)
abstract class AbstractRedisStrategyTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    protected LettuceConnectionFactory factory;
    protected RedisScriptExecutor executor;
    protected StringRedisTemplate raw;

    @BeforeEach
    void baseSetUp() {
        factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        factory.afterPropertiesSet();
        factory.start();
        executor = new RedisScriptExecutor(factory);
        raw = new StringRedisTemplate(factory);
        raw.afterPropertiesSet();
    }

    @AfterEach
    void baseTearDown() {
        factory.destroy();
    }

    /** Runs {@code callers} attempts on parallel virtual threads; returns how many returned {@code true}. */
    protected int countAdmitted(int callers, IntPredicate attempt) throws InterruptedException {
        AtomicInteger admitted = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(callers);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < callers; i++) {
                int idx = i;
                pool.submit(() -> {
                    try {
                        if (attempt.test(idx)) {
                            admitted.incrementAndGet();
                        }
                    } finally {
                        done.countDown();
                    }
                });
            }
            done.await();
        }
        return admitted.get();
    }

    /** A fresh high-cardinality scope per test, so the shared Redis needs no flush between tests. */
    protected static String uniqueScope() {
        return "user=" + UUID.randomUUID();
    }
}
