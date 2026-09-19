package dev.pointsman.gateway.ratelimit.recovery;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scripting.support.ResourceScriptSource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unknown U5, probed on the PINNED counter-store image the qualification fixture runs (load-test/docker-compose.yml),
 * not a floating tag: with the store over its memory limit under {@code noeviction}, the apply script's FIRST WRITE -
 * the pcall'd INCRBY probe - receives the OOM error and the script answers with that status having written nothing,
 * so the marker-value invariant holds across the boundary (no marker, no value, no sequence). On this image the
 * script is not rejected upfront; the probe is what keeps the refusal ahead of the marker. The caller treats the
 * status as transient (retried, then PRESERVED).
 */
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("U5: OOM refuses the apply script before execution on the pinned qualification image")
class ReconcileApplyOomProbeTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(
            "redis/redis-stack-server:7.4.0-v8@sha256:798ab84d9f266936b034ab11c4d04a2b8e4b441884c5aa7d17ac951eefdf742a")
            .withExposedPorts(6379);

    @Test
    void anOomStoreRefusesTheApplyBeforeAnyWrite() {
        LettuceConnectionFactory factory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        factory.afterPropertiesSet();
        factory.start();
        StringRedisTemplate raw = new StringRedisTemplate(factory);
        raw.afterPropertiesSet();
        try {
            String tag = UUID.randomUUID().toString();
            String counter = "{" + tag + "}:limitrule:" + UUID.randomUUID() + ":2026-09";
            String epoch = "{" + tag + "}:budget:epoch";
            String counters = "{" + tag + "}:budget:counters";
            String runId = raw.execute((org.springframework.data.redis.core.RedisCallback<String>) c -> {
                java.util.Properties p = c.serverCommands().info("server");
                return p == null ? null : p.getProperty("run_id");
            });
            raw.opsForValue().set(counter, "1000000");
            raw.opsForSet().add(counters, counter);
            raw.opsForHash().put(epoch, "generation", "1");
            raw.opsForHash().put(epoch, "redis_run_id", runId);
            raw.opsForHash().put(epoch, "seq", "0");
            // The store over its limit under noeviction, the way a production store hits maxmemory: FILL first (four
            // megabytes of payload), then set the limit below what is used, so writes are refused while reads and the
            // connection carry on (a limit of one byte, tried first, made the server drop the connection instead).
            raw.opsForValue().set("{" + tag + "}:filler", "x".repeat(4 * 1024 * 1024));
            raw.execute((org.springframework.data.redis.core.RedisCallback<Object>) c ->
                    c.execute("CONFIG", "SET".getBytes(), "maxmemory-policy".getBytes(), "noeviction".getBytes()));
            raw.execute((org.springframework.data.redis.core.RedisCallback<Object>) c ->
                    c.execute("CONFIG", "SET".getBytes(), "maxmemory".getBytes(), "2mb".getBytes()));
            DefaultRedisScript<String> apply = new DefaultRedisScript<>();
            apply.setScriptSource(new ResourceScriptSource(new ClassPathResource("lua/reconcile_delta.lua")));
            apply.setResultType(String.class);
            long created = System.currentTimeMillis();
            String opId = UUID.randomUUID() + ":g1";
            // WHAT THIS IMAGE DOES: the script is NOT rejected upfront (a first version expected a throw); it runs, and
            // its first write - the pcall'd INCRBY probe - receives the OOM error, so the script answers with that
            // status and has written nothing. The probe exists for exactly this: a refused write is found before the
            // marker, not after it.
            String status = raw.execute(apply, List.of(counter, counter + ":applied:" + (created / 900_000), epoch, counters),
                    opId, "-999965", "1", "3600000", Long.toString(created), "900000", Long.toString(created + 86_400_000L));
            assertThat(status).startsWith("apply_probe_failed:").contains("OOM");
            raw.execute((org.springframework.data.redis.core.RedisCallback<Object>) c ->
                    c.execute("CONFIG", "SET".getBytes(), "maxmemory".getBytes(), "0".getBytes()));
            assertThat(raw.opsForValue().get(counter)).as("nothing written: the value").isEqualTo("1000000");
            assertThat(raw.opsForSet().isMember(counter + ":applied:" + (created / 900_000), opId)).as("nothing written: the marker").isFalse();
            assertThat(raw.opsForHash().get(epoch, "seq")).as("nothing written: the sequence").isEqualTo("0");
            // And once memory is back, the same operation applies exactly once.
            assertThat(raw.execute(apply, List.of(counter, counter + ":applied:" + (created / 900_000), epoch, counters),
                    opId, "-999965", "1", "3600000", Long.toString(created), "900000", Long.toString(created + 86_400_000L))).isEqualTo("applied");
            assertThat(raw.opsForValue().get(counter)).isEqualTo("35");
        } finally {
            factory.destroy();
        }
    }
}
