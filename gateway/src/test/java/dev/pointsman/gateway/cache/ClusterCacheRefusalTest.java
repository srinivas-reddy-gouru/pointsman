package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.redis.RedisProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * M-CLUSTER-CACHE-REFUSES: a combination that would half-work refuses instead.
 *
 * <p><b>The half-state this closes was introduced by making cluster mode declarable.</b> The two
 * Spring Data factories learned to honour {@code mode} and {@code nodes}; the L2 semantic tier's
 * own Lettuce client did not. It reads host and port only. So an operator who declared
 *
 * <pre>
 * pointsman.redis.cache:
 *   mode: cluster
 *   nodes: "redis-1:6379,redis-2:6379,redis-3:6379"
 * </pre>
 *
 * got a cluster-aware identity L2 and cluster-aware pub/sub, and an L2 semantic cache still
 * dialling {@code localhost:6379} because host and port were never set. Point host at one cluster
 * member instead and it is no better: a standalone client MOVEDs on roughly two keys in three, so
 * the tier serves a third of its data and reports misses for the rest.
 *
 * <p>Both failures are quiet. A cache that answers wrongly is worse than one that refuses, and it
 * is worse in the specific way this codebase has spent a week removing - a feature wired to
 * something that is not there, saying nothing about it.
 *
 * <p>So the combination refuses at startup and names both ways out. When the L2 tier learns to
 * speak cluster, this test is the thing that has to be deleted deliberately rather than a
 * restriction anyone forgets was there.
 */
class ClusterCacheRefusalTest {

    private static RedisProperties props(String cacheMode) {
        RedisProperties.Node cache =
                new RedisProperties.Node("localhost", 6379, "", 250, cacheMode, "a:6379,b:6379");
        RedisProperties.Node counter =
                new RedisProperties.Node("localhost", 6379, "", 250, "standalone", "");
        return new RedisProperties(true, cache, counter, new RedisProperties.Pool(4, 2, 0, 100));
    }

    @Test
    @DisplayName("M-CLUSTER-CACHE-REFUSES: cluster cache + redis vector backend refuses at startup")
    void clusterCacheWithRedisVectorBackendRefuses() {
        assertThatThrownBy(() -> new CacheBackendConfig().cacheRedisClient(props("cluster")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("not supported yet")
                .as("the message must name both ways out, because a refusal that does not say what "
                        + "to do instead is just an outage")
                .hasMessageContaining("vector-backend=memory")
                .hasMessageContaining("single Redis");
    }

    @Test
    @DisplayName("standalone is unaffected, and the counter endpoint may still be clustered")
    void standaloneCacheStillBuilds() {
        assertThatCode(() -> new CacheBackendConfig().cacheRedisClient(props("standalone")).shutdown())
                .as("this refusal is about one unsupported combination, not about cluster mode")
                .doesNotThrowAnyException();
    }
}
