package dev.pointsman.gateway.routing;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import dev.pointsman.gateway.testkit.TestClock;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * NEW-2 (T-CHAOS, operator-gated) — the cooldown's cross-instance guarantee DEGRADES to instance-local on
 * the Redis-down fallback, so replicas herd a rate-limited deployment precisely when Redis is stressed.
 *
 * <p>{@link CooldownCache}'s Redis path makes one replica's 429 pause a deployment across <em>all</em>
 * replicas (the thundering-herd guard). But when Redis throws, {@code cooldown()} falls back to a local
 * {@link java.util.concurrent.ConcurrentHashMap} that no peer can see. This test demonstrates the herd: with
 * Redis down, replica A cools a deployment but replicas B and C cannot see it, so each independently keeps
 * routing to the rate-limited deployment and must absorb its OWN 429 before cooling — N replicas → N× the
 * 429 pressure, exactly when Redis is already under stress.
 *
 * <p><b>This is the red-first demonstration; it is NOT fixed here.</b> Ruling options for the operator:
 * <ol>
 *   <li><b>Accept</b> the local-fallback herd and document the degradation (local cooldown is still strictly
 *       better than no cooldown; the herd is bounded by {@code cooldown-seconds} and the outage duration).</li>
 *   <li><b>Bound</b> it — e.g. jitter the local-fallback cooldown window (spread the replicas' re-probes) or
 *       cap local-fallback aggressiveness, so N replicas don't re-hammer the deployment in lockstep.</li>
 * </ol>
 * Marked {@code @Tag("hardening")} (operator-gated, out of the default estate) until that ruling.
 */
@Tag("hardening")
class CooldownRedisDownHerdTest {

    private LettuceConnectionFactory deadFactory;

    @AfterEach
    void tearDown() {
        if (deadFactory != null) {
            deadFactory.destroy();
        }
    }

    /** A {@link StringRedisTemplate} whose every op throws (nothing listening) → the Redis-DOWN fallback path. */
    private StringRedisTemplate deadRedis() {
        deadFactory = new LettuceConnectionFactory(new RedisStandaloneConfiguration("localhost", 6390));
        deadFactory.afterPropertiesSet();
        deadFactory.start();
        StringRedisTemplate t = new StringRedisTemplate(deadFactory);
        t.afterPropertiesSet();
        return t;
    }

    @Test
    void redisDownMakesCooldownInstanceLocalSoReplicasHerdTheRateLimitedDeployment() {
        StringRedisTemplate down = deadRedis();
        // Three gateway replicas, all pointed at the (now-down) Redis → all take the local-fallback path.
        CooldownCache replicaA = new CooldownCache(Optional.of(down), 5, Clock.systemUTC());
        CooldownCache replicaB = new CooldownCache(Optional.of(down), 5, Clock.systemUTC());
        CooldownCache replicaC = new CooldownCache(Optional.of(down), 5, Clock.systemUTC());
        String deployment = "openai:gpt-4o";

        // Replica A takes a 429 and cools the deployment. With Redis UP this would pause ALL replicas.
        replicaA.cooldown(deployment);

        // A cooled — but only in its OWN local map (Redis threw).
        assertThat(replicaA.isOnCooldown(deployment)).as("A cooled locally").isTrue();
        // NEW-2 herd: B and C cannot see A's cooldown → they keep routing to the rate-limited deployment.
        assertThat(replicaB.isOnCooldown(deployment))
                .as("NEW-2: replica B cannot see A's cooldown → it herds the rate-limited deployment")
                .isFalse();
        assertThat(replicaC.isOnCooldown(deployment))
                .as("NEW-2: replica C cannot see A's cooldown → it herds too (N replicas → N× the 429 pressure)")
                .isFalse();
    }

    /**
     * NEW-2 (b) — the bound: jitter the local-fallback cooldown window so replicas that cool the same
     * deployment during a Redis outage recover at spread-out times, NOT in lockstep — no synchronized
     * re-probe herd when the window elapses. Deterministic via a {@link TestClock}: 50 replicas cool at one
     * instant, and at the midpoint of the jitter window the fleet is mixed (some recovered, some still
     * cooling). Without the jitter they all expire at exactly {@code cooldown} → all recovered here → red.
     */
    @Test
    void jitterSpreadsTheLocalFallbackCooldownSoReplicasDoNotReProbeInLockstep() {
        StringRedisTemplate down = deadRedis();
        TestClock clock = TestClock.atDefault();
        int cooldownSec = 5;
        long jitterMs = 2_000;
        int replicas = 50;
        String deployment = "openai:gpt-4o";

        List<CooldownCache> fleet = new ArrayList<>();
        for (int i = 0; i < replicas; i++) {
            fleet.add(new CooldownCache(Optional.of(down), cooldownSec, jitterMs, clock));
        }
        // All replicas take a 429 and cool the SAME deployment at the SAME instant (Redis down → local fallback).
        fleet.forEach(r -> r.cooldown(deployment));

        // At the midpoint of the jitter window the fleet is SPREAD — some recovered, some still cooling.
        clock.advance(Duration.ofSeconds(cooldownSec).plusMillis(jitterMs / 2));
        long stillCooling = fleet.stream().filter(r -> r.isOnCooldown(deployment)).count();
        assertThat(stillCooling)
                .as("NEW-2 (b): jitter spreads local-fallback recovery — %d replicas do not re-probe in lockstep",
                        replicas)
                .isGreaterThan(0L)
                .isLessThan((long) replicas);
    }
}
