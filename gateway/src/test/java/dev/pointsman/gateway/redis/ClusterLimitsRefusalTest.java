package dev.pointsman.gateway.redis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M-CLUSTER-LIMITS-REFUSED: rate limiting requires a single Redis, and says so at boot.
 *
 * <p><b>This is a ruling, not a limitation waiting to be lifted.</b> The reserve script takes every
 * counter a request touches in one check-then-apply pass, which is what makes a request never
 * half-spend a budget it was about to be refused for. Those keys cannot be made to share a hash
 * slot: {@code LimitResolver} walks the scope path root-first and collects rules from every scope,
 * plus a platform ceiling that is deliberately one counter for all tenants. Tagging by the
 * request's scope co-locates the call and fragments the shared counters; tagging by each counter's
 * own scope keeps them whole and leaves the call spanning slots. Both requirements cannot hold
 * while rules span scopes, and {@link dev.pointsman.gateway.core.scope.ScopePath} refuses a path
 * that does not end at the platform root, so a path is never one level.
 *
 * <p>Splitting into one reserve per scope does work and was measured: 2.38x latency, 0.42x
 * throughput, because the cost is round trips rather than keys. On a control plane whose whole
 * overhead is 2.43 ms that is a 45 percent tax on every request of every deployment, to buy
 * cluster support most will never use. Rejected on the number.
 *
 * <p>Two alternatives were also rejected. A cluster-only code path means two implementations of
 * one admission policy, which is the drift class this codebase has spent weeks removing and the
 * worst place to have it, because the divergence would be silent and about money. And refusing
 * only when rules span scopes sounds narrower but is not: a platform ceiling plus any rule is two
 * scopes, so it would refuse nearly every deployment while sounding conditional.
 *
 * <p>A flat refusal is the honest shape. Nobody discovers a 45 percent tax, and nobody discovers a
 * silent divergence about money.
 */
class ClusterLimitsRefusalTest {

    private static RedisProperties props(String counterMode) {
        return new RedisProperties(true,
                new RedisProperties.Node("localhost", 6379, "", 250, "standalone", ""),
                new RedisProperties.Node("localhost", 6379, "", 250, counterMode, "a:6379,b:6379"),
                new RedisProperties.Pool(4, 2, 0, 100));
    }

    private static LettuceConnectionFactory factory() {
        LettuceConnectionFactory f = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration("localhost", 6379));
        f.afterPropertiesSet();
        return f;
    }

    @Test
    @DisplayName("M-CLUSTER-LIMITS-REFUSED: a clustered counter endpoint refuses at boot, naming the way out")
    void clusteredCounterEndpointRefuses() {
        assertThatThrownBy(() -> new RedisScriptExecutor(factory(), new RedisBreaker(), props("cluster")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not supported")
                .as("a refusal that does not say what to do instead is just an outage")
                .hasMessageContaining("counter.mode=standalone")
                .as("and it must say how much of cluster mode still works, or an operator reads it "
                        + "as 'cluster is unsupported' and stops")
                .hasMessageContaining("Cluster mode is supported everywhere else");
    }

    @Test
    @DisplayName("a standalone counter endpoint is unaffected")
    void standaloneCounterEndpointBuilds() {
        assertThatCode(() -> new RedisScriptExecutor(factory(), new RedisBreaker(), props("standalone")))
                .doesNotThrowAnyException();
    }
}
