package dev.pointsman.gateway.measurement;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * MEASUREMENT 1 from docs/project/design/multi-instance-and-redis.md section 10: how many
 * invocations of {@code limit_rule_reserve.lua} one Redis node sustains, against one hash slot.
 *
 * <p><b>What ruling this feeds.</b> Section 2 rules that rule counters are hash-tagged by
 * {@code scopeId}, which puts one tenant's whole counter set on one slot, and answers the
 * hot-slot objection with arithmetic: a tenant would need five figures of requests per second
 * before its slot became the constraint. That arithmetic rests on an ESTIMATE of 10,000 to 30,000
 * script invocations per second per node, derived from the script's shape rather than measured.
 * <b>If the real number is 3,000 the ruling needs revisiting for large tenants.</b>
 *
 * <p><b>Why it is a measurement and not a test.</b> It asserts nothing about performance - a
 * throughput assertion would be a flake on shared hardware, and the number is wanted for a
 * decision rather than as a gate. It is tagged {@code measurement}, excluded from the estate
 * alongside {@code hardening} and {@code cluster}, and prints its result for a human to read.
 *
 * <p><b>Read the number with its hardware.</b> Run on a developer laptop it is a FLOOR, not the
 * answer: the JVM, Docker and the load generator share four cores with the Redis under test. The
 * figure that should inform the ruling comes from CI, where the same contention exists but the
 * hardware is known and repeatable. Both are printed with the core count so a reader can tell
 * which they are looking at.
 *
 * <p><b>Named ...Test against its own nature</b>, because surefire only discovers classes matching
 * {@code *Test}, {@code Test*}, {@code *Tests} or {@code *TestCase}. The first version of this
 * class was called {@code ReserveThroughputMeasurement} and was silently never run - the profile
 * selected it and surefire never saw it, which reported as "Tests run: 0" and a green build. The
 * tag and the profile carry the meaning; the suffix is only there to be found.
 *
 * <p>The counter set is five token-bucket counters sharing one hash tag - representative of a
 * request touching a scope rule, a principal rule, a credential rule and a session rule, in the
 * post-tagging shape where they all land on one slot. That is the case the ruling is about.
 */
@Tag("measurement")
@Testcontainers
class ReserveThroughputMeasurementTest {

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>("redis:8-alpine").withExposedPorts(6379);

    private static final int COUNTERS = 5;
    private static final int WARMUP_SECONDS = 3;
    private static final int MEASURE_SECONDS = 10;

    @Test
    @DisplayName("MEASUREMENT: limit_rule_reserve.lua invocations per second against one slot")
    void reserveThroughputAgainstOneSlot() throws Exception {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        factory.afterPropertiesSet();
        StringRedisTemplate redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();

        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("lua/limit_rule_reserve.lua"));
        script.setResultType(List.class);

        int threads = Math.max(2, Runtime.getRuntime().availableProcessors());
        for (int t : new int[] { 1, threads }) {
            Result r = drive(redis, script, t);
            System.out.printf(
                    "%n[measurement] reserve script, %d counters, one slot, %d thread(s) on %d cores%n"
                    + "              throughput = %,d invocations/sec%n"
                    + "              mean = %.3f ms   p99 = %.3f ms   (n = %,d)%n",
                    COUNTERS, t, Runtime.getRuntime().availableProcessors(),
                    r.perSecond, r.meanMillis, r.p99Millis, r.samples);
        }
        System.out.println("""
                
                [measurement] How to read this: the design's hot-slot ruling assumed 10,000 to
                              30,000 per second per node. A laptop figure is a FLOOR - the load
                              generator, Docker and Redis share the same cores. If CI reports
                              materially under 10,000, section 2's ruling wants revisiting for
                              large tenants.
                """);
    }

    /**
     * MEASUREMENT 3: what splitting the reserve per scope costs.
     *
     * <p>The tagging ruling turned on this. {@code LimitResolver} walks the scope path and collects
     * rules from every scope, so one reserve call spans scopes - and no single hash tag can both
     * co-locate a call's keys and keep a shared counter from fragmenting. The proposed fix is one
     * reserve call per scope, trading one call of N keys for S calls of N/S keys.
     *
     * <p>Redis is single-threaded per shard and these scripts are microseconds of work, so the cost
     * should be dominated by round trips rather than by keys - three calls costing about three
     * times one, whatever the key count. This measures whether that reasoning holds, because it
     * decides whether cluster support taxes every request on every deployment, including the
     * majority that will never run a cluster.
     */
    @Test
    @DisplayName("MEASUREMENT: one reserve of 5 keys vs three reserves of 2 keys, the per-scope split")
    void perScopeSplitCost() throws Exception {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        factory.afterPropertiesSet();
        StringRedisTemplate redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();
        DefaultRedisScript<List> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("lua/limit_rule_reserve.lua"));
        script.setResultType(List.class);

        int threads = Math.max(2, Runtime.getRuntime().availableProcessors());
        Result single = driveSplit(redis, script, threads, 1, 5);
        Result split = driveSplit(redis, script, threads, 3, 2);

        System.out.printf("%n[measurement-3] per-scope split cost, %d threads on %d cores%n"
                + "   TODAY   1 call  x 5 keys : %,d decisions/sec, mean %.3f ms, p99 %.3f ms%n"
                + "   SPLIT   3 calls x 2 keys : %,d decisions/sec, mean %.3f ms, p99 %.3f ms%n"
                + "   ratio   %.2fx the latency, %.2fx the throughput%n"
                + "   NOTE    a decision is one ADMISSION - for SPLIT that is all three calls, "
                + "which is what a request actually pays%n",
                threads, Runtime.getRuntime().availableProcessors(),
                single.perSecond, single.meanMillis, single.p99Millis,
                split.perSecond, split.meanMillis, split.p99Millis,
                split.meanMillis / single.meanMillis,
                (double) split.perSecond / single.perSecond);
        factory.destroy();
    }

    /** One admission decision = {@code calls} reserves of {@code keysPerCall} keys each. */
    private Result driveSplit(StringRedisTemplate redis, RedisScript<List> script, int threads,
                              int calls, int keysPerCall) throws Exception {
        List<List<String>> keySets = new ArrayList<>();
        for (int c = 0; c < calls; c++) {
            String tag = "{scope" + c + ":" + UUID.randomUUID() + "}";
            List<String> ks = new ArrayList<>();
            for (int i = 0; i < keysPerCall; i++) {
                ks.add("rl:tb:" + tag + ":limitrule:r" + c + "_" + i + ":-:-");
            }
            keySets.add(ks);
        }
        runSplit(redis, script, keySets, keysPerCall, threads, WARMUP_SECONDS, null);
        List<Long> lat = java.util.Collections.synchronizedList(new ArrayList<>());
        long t0 = System.nanoTime();
        long n = runSplit(redis, script, keySets, keysPerCall, threads, MEASURE_SECONDS, lat);
        double sec = (System.nanoTime() - t0) / 1e9;
        long[] sorted = lat.stream().mapToLong(Long::longValue).sorted().toArray();
        double mean = Arrays.stream(sorted).average().orElse(0) / 1e6;
        double p99 = sorted.length == 0 ? 0
                : sorted[(int) Math.min(sorted.length - 1, Math.round(sorted.length * 0.99))] / 1e6;
        return new Result(Math.round(n / sec), mean, p99, n);
    }

    private long runSplit(StringRedisTemplate redis, RedisScript<List> script,
                          List<List<String>> keySets, int keysPerCall, int threads, int seconds,
                          List<Long> latencies) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicLong done = new AtomicLong();
        CountDownLatch start = new CountDownLatch(1);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    while (System.nanoTime() < deadline) {
                        long began = System.nanoTime();
                        for (List<String> ks : keySets) {          // ONE admission decision
                            redis.execute(script, ks, argsFor(keysPerCall));
                        }
                        if (latencies != null) {
                            latencies.add(System.nanoTime() - began);
                        }
                        done.incrementAndGet();
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }
        start.countDown();
        pool.shutdown();
        pool.awaitTermination(seconds + 30L, TimeUnit.SECONDS);
        return done.get();
    }

    private Object[] argsFor(int counters) {
        List<String> a = new ArrayList<>(1 + counters * 7);
        a.add(Long.toString(System.currentTimeMillis()));
        for (int i = 0; i < counters; i++) {
            a.addAll(Arrays.asList("tb", "rpm", "1", "1000000000", "1000", "60000", "1"));
        }
        return a.toArray();
    }

    private record Result(long perSecond, double meanMillis, double p99Millis, long samples) { }

    private Result drive(StringRedisTemplate redis, RedisScript<List> script, int threads)
            throws Exception {
        // One hash tag for the whole set: the post-tagging shape the ruling is about.
        String tag = "{scope:" + UUID.randomUUID() + "}";
        List<String> keys = new ArrayList<>(COUNTERS);
        for (int i = 0; i < COUNTERS; i++) {
            keys.add("rl:tb:" + tag + ":limitrule:rule" + i + ":-:-");
        }

        run(redis, script, keys, threads, WARMUP_SECONDS, null);   // warm: SHA cached, buckets exist
        List<Long> latencies = java.util.Collections.synchronizedList(new ArrayList<>());
        long started = System.nanoTime();
        long count = run(redis, script, keys, threads, MEASURE_SECONDS, latencies);
        double elapsedSec = (System.nanoTime() - started) / 1e9;

        long[] sorted = latencies.stream().mapToLong(Long::longValue).sorted().toArray();
        double mean = Arrays.stream(sorted).average().orElse(0) / 1e6;
        double p99 = sorted.length == 0 ? 0
                : sorted[(int) Math.min(sorted.length - 1, Math.round(sorted.length * 0.99))] / 1e6;
        return new Result(Math.round(count / elapsedSec), mean, p99, count);
    }

    private long run(StringRedisTemplate redis, RedisScript<List> script, List<String> keys,
                     int threads, int seconds, List<Long> latencies) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicLong done = new AtomicLong();
        CountDownLatch start = new CountDownLatch(1);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        for (int i = 0; i < threads; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    while (System.nanoTime() < deadline) {
                        long t0 = System.nanoTime();
                        redis.execute(script, keys, args());
                        long took = System.nanoTime() - t0;
                        if (latencies != null) {
                            latencies.add(took);
                        }
                        done.incrementAndGet();
                    }
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
        }
        start.countDown();
        pool.shutdown();
        pool.awaitTermination(seconds + 30L, TimeUnit.SECONDS);
        return done.get();
    }

    /** now_ms, then 7 args per counter: type, metric, amount, capacity, aux, ttl, gate. */
    private Object[] args() {
        List<String> a = new ArrayList<>(1 + COUNTERS * 7);
        a.add(Long.toString(System.currentTimeMillis()));
        for (int i = 0; i < COUNTERS; i++) {
            a.add("tb");                 // token bucket, the rpm/tpm shape
            a.add("rpm");
            a.add("1");                  // consume one
            a.add("1000000000");         // capacity high enough never to refuse during the run
            a.add("1000");               // refill per ms
            a.add("60000");              // ttl
            a.add("1");                  // BLOCK: a gating counter, the case that must stay atomic
        }
        return a.toArray();
    }
}
