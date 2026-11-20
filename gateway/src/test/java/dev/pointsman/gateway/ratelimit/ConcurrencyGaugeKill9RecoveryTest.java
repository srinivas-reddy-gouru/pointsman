package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.redis.RedisScriptExecutor;
import dev.pointsman.gateway.testkit.ConcurrencyOrphanHolder;
import dev.pointsman.gateway.testkit.TestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 2d-2 — the kill-9 crash-recovery launch-gate (the SPOF proof), in its honest FORM: a <b>real external
 * process</b> that holds an in-flight request's resources in shared Redis, then a <b>real SIGKILL</b>
 * ({@link Process#destroyForcibly()} — not a graceful shutdown, not a WireMock fault), then recovery by the
 * surviving instance's backstop. This is the only form that proves the point: a SIGKILL runs NO
 * {@code finally}, no shutdown hook, no {@code doFinally} — the resources are genuinely orphaned, exactly as
 * when a pod is OOM-killed or {@code kill -9}'d mid-stream.
 *
 * <p>Three load-bearing assertions: (a) the slot is really held while the process lives AND still held right
 * after the kill (non-vacuous — the SIGKILL skipped every release path); (b) the aged orphan is reclaimed by
 * the {@link ConcurrencyGauge} eviction backstop once its start time is older than {@code max-duration-ms};
 * (c) a surviving/restarted instance still serves (the gauge is not permanently wedged). The reclaim timing
 * uses the {@link TestClock} seam — the surviving gauge's clock is advanced past the orphan's real start
 * time + the window, so the reclaim is deterministic with <b>no sleeping</b>, even across the process
 * boundary (we read the orphan's real score and advance relative to it).
 *
 * <p><b>Mutation:</b> delete the {@code ZREMRANGEBYSCORE} eviction line from {@code concurrency_admit.lua}
 * and the orphan never reclaims — assertion (b) reddens. Restore → green.
 */
@Testcontainers(disabledWithoutDocker = true)
class ConcurrencyGaugeKill9RecoveryTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private static final long MAX_DURATION_MS = 600_000;   // production eviction window (2× the 5-min SSE cap)

    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;
    private RedisScriptExecutor executor;

    @BeforeEach
    void setUp() {
        factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        factory.afterPropertiesSet();
        factory.start();
        redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        executor = new RedisScriptExecutor(factory);
    }

    @AfterEach
    void tearDown() {
        factory.destroy();
    }

    @Test
    void aSigkilledInstancesOrphanedSlotIsReclaimedByTheEvictionBackstop() throws Exception {
        String scope = "key=" + UUID.randomUUID();
        String reqId = "req-" + UUID.randomUUID();
        String gaugeKey = "conc:" + scope;
        String budgetKey = "rl:fw:kill9:" + UUID.randomUUID();
        long budgetTtlMs = 60_000;   // the reservation's TTL backstop (a short stand-in for the budget window)

        Process holder = spawnHolder(scope, reqId, budgetKey, budgetTtlMs);
        try {
            awaitHeldSignal(holder);

            // (a) non-vacuous: the slot + reservation ARE held in shared Redis by the live process.
            assertThat(zcard(gaugeKey)).as("the slot is held while the process lives").isEqualTo(1L);
            assertThat(redis.opsForValue().get(budgetKey)).as("the budget reservation is held").isNotNull();
            Double orphanScore = redis.opsForZSet().score(gaugeKey, reqId);
            assertThat(orphanScore).as("orphan carries its real start-time score").isNotNull();

            // ── kill -9 (real SIGKILL): no finally, no shutdown hook, no doFinally runs ──
            holder.destroyForcibly();
            assertThat(holder.waitFor(10, TimeUnit.SECONDS)).as("the holder process actually died").isTrue();

            // (a, cont.) still held AFTER the kill → the SIGKILL ran no release: the slot is genuinely orphaned.
            assertThat(zcard(gaugeKey))
                    .as("SIGKILL ran no release path → the slot is ORPHANED, not gracefully freed")
                    .isEqualTo(1L);

            // ── recovery by the surviving instance's backstop, deterministic via the Clock seam ──
            // Advance a surviving gauge's clock past (orphan start + window); its admit ZREMRANGEBYSCOREs the aged orphan.
            TestClock survivorClock = TestClock.atEpochMillis((long) (double) orphanScore + MAX_DURATION_MS + 1);
            ConcurrencyGauge survivor = new ConcurrencyGauge(executor, MAX_DURATION_MS, survivorClock);
            boolean probeAdmitted = survivor.admit(scope, 5, "probe-" + UUID.randomUUID());

            // (b) reclaimed: the aged orphan is evicted by the backstop once older than max-duration-ms.
            assertThat(redis.opsForZSet().score(gaugeKey, reqId))
                    .as("orphaned slot reclaimed by the eviction backstop past max-duration-ms")
                    .isNull();
            // (c) not wedged: the surviving/restarted instance still serves — the probe was admitted.
            assertThat(probeAdmitted)
                    .as("a surviving instance still serves (the gauge is not permanently wedged)")
                    .isTrue();

            // The reservation's backstop is its bounded TTL (self-heals; not a permanent leak) — asserted, not waited.
            Long budgetTtl = redis.getExpire(budgetKey, TimeUnit.MILLISECONDS);
            assertThat(budgetTtl)
                    .as("the orphaned budget reservation carries a bounded TTL → it self-heals at expiry")
                    .isGreaterThan(0L);
        } finally {
            holder.destroyForcibly();
        }
    }

    private Process spawnHolder(String scope, String reqId, String budgetKey, long budgetTtlMs) throws Exception {
        String javaBin = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
        String classpath = System.getProperty("java.class.path");
        ProcessBuilder pb = new ProcessBuilder(javaBin, "-cp", classpath,
                ConcurrencyOrphanHolder.class.getName(),
                REDIS.getHost(), String.valueOf(REDIS.getMappedPort(6379)),
                scope, reqId, budgetKey, String.valueOf(budgetTtlMs));
        pb.redirectErrorStream(true);
        return pb.start();
    }

    /** Read the holder's stdout on a daemon thread until it prints HELD (bounded wait, no fixed sleep). */
    private void awaitHeldSignal(Process holder) throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        StringBuilder out = new StringBuilder();
        Thread reader = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(holder.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    out.append(line).append('\n');
                    if (line.contains("HELD")) {
                        held.countDown();
                    }
                }
            } catch (Exception ignored) {
                // stream closes when the process dies — the latch await decides success
            }
        });
        reader.setDaemon(true);
        reader.start();
        assertThat(held.await(30, TimeUnit.SECONDS))
                .as("holder signalled HELD within 30s; process output so far:%n%s", out)
                .isTrue();
    }

    private long zcard(String key) {
        Long z = redis.opsForZSet().zCard(key);
        return z == null ? 0L : z;
    }
}
