package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.redis.RedisScriptExecutor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * v1 qualification Q02.14 (25 September 2026): the RESERVE refused by the store at each of its mutation boundaries, on
 * the PINNED counter-store image of the v1 profile. Redis runs a script's commands one by one and keeps what already ran
 * when a later command errors (no rollback), so a command the store refuses part-way - an ACL narrowed by an operator -
 * could leave a hold on a counter with no marker saying so; the resolver would then read "no marker" as "never
 * applied", tombstone it, and the hold would leak silently. The reserve now writes its marker FIRST (state applying)
 * and records each cost counter in it right after applying it, so whatever boundary refuses, the marker says exactly
 * what was applied and the release gives back exactly that - checked here against the independent witness (the raw
 * counter value), for every write command the reserve runs.
 *
 * <p>OOM is the other refusal: on this image a script's first write receives the OOM error and later writes are
 * allowed (ReconcileApplyOomProbeTest), so an OOM refusal writes nothing - pinned below too.
 */
@Testcontainers(disabledWithoutDocker = true)
@DisplayName("Q02.14 reserve refused at each mutation boundary: the marker always states exactly what was applied")
class ReserveMutationBoundaryTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>(
            "redis/redis-stack-server:7.4.0-v8@sha256:798ab84d9f266936b034ab11c4d04a2b8e4b441884c5aa7d17ac951eefdf742a")
            .withExposedPorts(6379);

    static final long HOLD = 900_000L;
    static final long BASE = 5_000_000L;
    static final long TTL = 3_600_000L;
    static LettuceConnectionFactory adminFactory;
    static StringRedisTemplate raw;
    static RedisScriptExecutor admin;
    String tag, counterA, counterB, epoch, counters;

    @BeforeAll
    static void connect() {
        adminFactory = new LettuceConnectionFactory(new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        adminFactory.afterPropertiesSet();
        adminFactory.start();
        raw = new StringRedisTemplate(adminFactory);
        raw.afterPropertiesSet();
        admin = new RedisScriptExecutor(adminFactory);
    }

    @AfterAll
    static void close() {
        adminFactory.destroy();
    }

    @BeforeEach
    void seed() {
        tag = UUID.randomUUID().toString();
        counterA = "{" + tag + "}:limitrule:" + UUID.randomUUID() + ":m2026-09";
        counterB = "{" + tag + "}:limitrule:" + UUID.randomUUID() + ":credential=x:m2026-09";
        epoch = "{" + tag + "}:budget:epoch";
        counters = "{" + tag + "}:budget:counters";
        raw.opsForHash().put(epoch, "generation", "1");
        raw.opsForHash().put(epoch, "redis_run_id", admin.serverRunId());
        raw.opsForHash().put(epoch, "seq", "0");
        raw.opsForHash().put(epoch, "active", "1");
        for (String c : List.of(counterA, counterB)) {
            raw.opsForValue().set(c, Long.toString(BASE));
            raw.opsForSet().add(counters, c);
        }
    }

    /** An executor speaking as a user allowed everything but {@code denied}. */
    private RedisScriptExecutor deniedOne(String denied) {
        String user = "no" + denied.toLowerCase(java.util.Locale.ROOT) + "-" + UUID.randomUUID().toString().substring(0, 8);
        raw.execute((org.springframework.data.redis.core.RedisCallback<Object>) c -> c.execute("ACL",
                "SETUSER".getBytes(), user.getBytes(), "on".getBytes(), ">pw".getBytes(), "~*".getBytes(), "&*".getBytes(),
                "+@all".getBytes(), ("-" + denied).getBytes()));
        RedisStandaloneConfiguration conf = new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379));
        conf.setUsername(user);
        conf.setPassword("pw");
        LettuceConnectionFactory f = new LettuceConnectionFactory(conf);
        f.afterPropertiesSet();
        f.start();
        return new RedisScriptExecutor(f);
    }

    /** One marker-bearing reserve of HOLD on both counters (counterB optionally created from an init value). */
    @SuppressWarnings("unchecked")
    private List<Long> reserve(RedisScriptExecutor as, UUID request, boolean initB) {
        List<String> keys = List.of(counterA, counterB, epoch, counters, LimitRuleEngine.reserveMarkerKey(tag, request));
        List<String> argv = new ArrayList<>(List.of("1000"));
        for (int i = 0; i < 2; i++) {
            argv.addAll(List.of("cost", "budget", Long.toString(HOLD), "100000000", "0", "86400000", "1"));
        }
        argv.addAll(List.of("1", "0", "-", initB ? Long.toString(BASE) : "-", "rsv", Long.toString(TTL)));
        return as.evalLongs(as.listScript("lua/limit_rule_reserve.lua"), keys, argv.toArray(String[]::new));
    }

    private String release(RedisScriptExecutor as, UUID request, String mode) {
        return as.evalString(as.stringScript("lua/reservation_release.lua"),
                List.of(LimitRuleEngine.reserveMarkerKey(tag, request), epoch, counters, counterA, counterB),
                mode, "1", Long.toString(TTL));
    }

    /** Every message in a throwable's cause chain: the client wraps the server's error ("Error in execution"). */
    private static String chain(Throwable t) {
        StringBuilder all = new StringBuilder();
        for (Throwable c = t; c != null; c = c.getCause() == c ? null : c.getCause()) all.append(c.getMessage()).append(" | ");
        return all.toString();
    }

    private long value(String key) {
        return Long.parseLong(raw.opsForValue().get(key));
    }

    private String markerState(UUID request) {
        Object s = raw.opsForHash().get(LimitRuleEngine.reserveMarkerKey(tag, request), "state");
        return s == null ? null : s.toString();
    }

    @Test
    @DisplayName("healthy: both holds applied and recorded; the release gives both back once")
    void aHealthyReserveRecordsBothHoldsAndReleasesThemOnce() {
        UUID request = UUID.randomUUID();
        assertThat(reserve(admin, request, false).get(0)).isZero();
        assertThat(value(counterA)).isEqualTo(BASE + HOLD);
        assertThat(value(counterB)).isEqualTo(BASE + HOLD);
        assertThat(markerState(request)).isEqualTo("held");
        assertThat(release(admin, request, "release")).isEqualTo("released");
        assertThat(release(admin, request, "release")).isEqualTo("already_released");
        assertThat(value(counterA)).isEqualTo(BASE);
        assertThat(value(counterB)).isEqualTo(BASE);
    }

    /**
     * Every write command of the reserve's apply phase, refused in turn. Whatever it left, the resolver's resolve pass
     * (run as the gateway would, here as the unrestricted operator after the ACL is repaired) must bring both counters
     * back to exactly what they held before - never a silent hold, never a subtraction of spend the reserve did not add.
     */
    @Test
    void aReserveRefusedAtAnyWriteLeavesAMarkerThatGivesBackExactlyWhatWasApplied() {
        for (String denied : List.of("INCRBY", "PEXPIRE", "HINCRBY", "HSET")) {
            seed();
            UUID request = UUID.randomUUID();
            RedisScriptExecutor restricted = deniedOne(denied);
            assertThatThrownBy(() -> reserve(restricted, request, false)).as(denied + " refused").isInstanceOf(RuntimeException.class);
            long appliedA = value(counterA) - BASE;
            long appliedB = value(counterB) - BASE;
            String status = release(admin, request, "resolve");
            assertThat(status).as(denied + ": resolved from the marker, whatever it recorded").isIn("released", "cancelled");
            assertThat(value(counterA)).as(denied + ": counter A back to its value before the reserve (applied %d)", appliedA)
                    .isEqualTo(BASE);
            assertThat(value(counterB)).as(denied + ": counter B back to its value before the reserve (applied %d)", appliedB)
                    .isEqualTo(BASE);
            assertThat(release(admin, request, "resolve")).as(denied + ": a repeat changes nothing")
                    .isIn("already_released", "already_cancelled");
            assertThat(value(counterA)).isEqualTo(BASE);
            assertThat(value(counterB)).isEqualTo(BASE);
        }
    }

    @Test
    @DisplayName("SADD refused while creating a counter from its init value: the created balance is not a hold and stays")
    void aReserveRefusedWhileCreatingACounterNeverGivesBackTheInitialBalance() {
        raw.delete(counterB);
        raw.opsForSet().remove(counters, counterB);
        UUID request = UUID.randomUUID();
        RedisScriptExecutor restricted = deniedOne("SADD");
        assertThatThrownBy(() -> reserve(restricted, request, true)).isInstanceOf(RuntimeException.class);
        String status = release(admin, request, "resolve");
        assertThat(status).isIn("released", "cancelled");
        assertThat(value(counterA)).as("counter A's hold, if applied, given back").isEqualTo(BASE);
        String b = raw.opsForValue().get(counterB);
        assertThat(b == null ? BASE : Long.parseLong(b)).as("counter B holds at most its initial balance, never a hold").isEqualTo(BASE);
    }

    @Test
    @DisplayName("OOM: the reserve's first write is refused and nothing is written - no counter, no marker, no sequence")
    void anOomStoreRefusesTheReserveBeforeAnyWrite() {
        UUID request = UUID.randomUUID();
        raw.opsForValue().set("{" + tag + "}:filler", "x".repeat(4 * 1024 * 1024));
        raw.execute((org.springframework.data.redis.core.RedisCallback<Object>) c ->
                c.execute("CONFIG", "SET".getBytes(), "maxmemory-policy".getBytes(), "noeviction".getBytes()));
        raw.execute((org.springframework.data.redis.core.RedisCallback<Object>) c ->
                c.execute("CONFIG", "SET".getBytes(), "maxmemory".getBytes(), "2mb".getBytes()));
        try {
            Throwable refused = org.assertj.core.api.Assertions.catchThrowable(() -> reserve(admin, request, false));
            assertThat(chain(refused)).as("the server's refusal, anywhere in the client's cause chain").contains("OOM");
        } finally {
            raw.execute((org.springframework.data.redis.core.RedisCallback<Object>) c ->
                    c.execute("CONFIG", "SET".getBytes(), "maxmemory".getBytes(), "0".getBytes()));
            raw.delete("{" + tag + "}:filler");
        }
        assertThat(value(counterA)).isEqualTo(BASE);
        assertThat(value(counterB)).isEqualTo(BASE);
        assertThat(markerState(request)).isNull();
        assertThat(raw.opsForHash().get(epoch, "seq")).isEqualTo("0");
    }

    @Test
    @DisplayName("WRONGTYPE counter: refused in the check phase, nothing written")
    void aWrongTypeCounterIsRefusedBeforeAnyWrite() {
        raw.delete(counterB);
        raw.opsForHash().put(counterB, "x", "1");
        UUID request = UUID.randomUUID();
        List<Long> result = null;
        try {
            result = reserve(admin, request, false);
        } catch (RuntimeException refused) {
            assertThat(chain(refused)).contains("WRONGTYPE");
        }
        if (result != null) {
            assertThat(result.get(0)).as("a verdict other than RESERVED").isNotZero();
        }
        assertThat(value(counterA)).isEqualTo(BASE);
        assertThat(markerState(request)).isNull();
        assertThat(raw.opsForHash().get(epoch, "seq")).isEqualTo("0");
    }
}
