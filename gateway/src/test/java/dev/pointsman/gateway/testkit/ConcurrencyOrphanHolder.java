package dev.pointsman.gateway.testkit;

import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;

/**
 * A throwaway process for the kill-9 crash-recovery gate ({@code ConcurrencyGaugeKill9RecoveryTest}). It
 * writes the exact Redis state a real in-flight request holds — a concurrency-gauge ZSET slot (member=
 * requestId, score=start-ms) and a budget-reservation counter with the window TTL — prints {@code HELD}, then
 * blocks forever. The test {@code destroyForcibly()}s it (SIGKILL), so NO cleanup / finally / shutdown hook
 * runs: the resources are orphaned in shared Redis exactly as they would be if the gateway JVM were killed
 * mid-request. Recovery is then the surviving instance's backstop, not this process.
 *
 * <p>args: {@code <host> <port> <scope> <requestId> <budgetKey> <budgetTtlMs>}
 */
public final class ConcurrencyOrphanHolder {

    private ConcurrencyOrphanHolder() { }

    public static void main(String[] args) throws Exception {
        String host = args[0];
        int port = Integer.parseInt(args[1]);
        String scope = args[2];
        String requestId = args[3];
        String budgetKey = args[4];
        long budgetTtlMs = Long.parseLong(args[5]);

        LettuceConnectionFactory factory = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(host, port));
        factory.afterPropertiesSet();
        factory.start();
        StringRedisTemplate redis = new StringRedisTemplate(factory);
        redis.afterPropertiesSet();

        // The concurrency slot (what ConcurrencyGauge.admit writes): conc:<scope> ZADD score=now member=reqId.
        redis.opsForZSet().add("conc:" + scope, requestId, System.currentTimeMillis());
        // A budget reservation (what the fixed-window reserve holds): a counter with the window TTL backstop.
        redis.opsForValue().set(budgetKey, "500000", Duration.ofMillis(budgetTtlMs));   // 500000 micros = $0.50

        System.out.println("HELD");
        System.out.flush();

        Thread.sleep(Long.MAX_VALUE);   // hold the resources until SIGKILLed — no cleanup will ever run
    }
}
