package dev.pointsman.gateway.redis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisClusterConfiguration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What can be asserted about cluster mode WITHOUT a cluster.
 *
 * <p>{@link ClusterClientTest} is the test that proves the client follows redirects, and it cannot
 * run on macOS - Redis Cluster advertises container IPs that a host-run client cannot reach. This
 * covers the part that does not need a live cluster: that declaring the mode selects the right
 * Spring Data configuration, and that an unrecognised mode refuses rather than defaulting.
 *
 * <p>It is not a substitute. Building a {@code RedisClusterConfiguration} says nothing about
 * whether a MOVED is followed at runtime. Keeping the two tests separate keeps that honest.
 */
class ClusterConfigTest {

    private static RedisProperties props(String mode, String nodes) {
        RedisProperties.Node node = new RedisProperties.Node("h", 6379, "", 250, mode, nodes);
        return new RedisProperties(true, node, node, new RedisProperties.Pool(4, 2, 0, 100));
    }

    @Test
    @DisplayName("M-CLUSTER-MODE-DECLARED: cluster mode builds a cluster configuration, standalone a standalone one")
    void modeSelectsTheConfiguration() {
        LettuceConnectionFactory clustered =
                new RedisConfig().counterConnectionFactory(props("cluster", "a:6379,b:6379,c:6379"));
        assertThat(clustered.getClusterConfiguration())
                .as("declaring cluster must actually produce a cluster client, not a standalone one "
                        + "that works until a key moves").isInstanceOf(RedisClusterConfiguration.class);
        assertThat(clustered.getClusterConfiguration().getClusterNodes())
                .as("all three seeds are used - Lettuce discovers the rest from any reachable one")
                .hasSize(3);

        LettuceConnectionFactory standalone =
                new RedisConfig().counterConnectionFactory(props("standalone", ""));
        assertThat(standalone.getClusterConfiguration()).isNull();
        assertThat(standalone.getStandaloneConfiguration()).isInstanceOf(RedisStandaloneConfiguration.class);
    }

    /**
     * M-CLUSTER-MODE-REFUSES: an unrecognised mode fails at startup rather than defaulting.
     *
     * <p>Defaulting a typo to standalone is the silent-mode failure this codebase has spent the
     * week removing: it would work perfectly against a cluster until a key moved to another shard,
     * then present as sporadic MOVED errors that look like anything but a misconfiguration.
     */
    @Test
    @DisplayName("M-CLUSTER-MODE-REFUSES: an unknown mode refuses rather than guessing")
    void anUnknownModeRefuses() {
        assertThatThrownBy(() -> props("clustr", ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be 'standalone' or 'cluster'")
                .hasMessageContaining("Refusing to guess");
    }

    @Test
    @DisplayName("seeds fall back to host:port when no explicit node list is given")
    void seedsFallBackToHostPort() {
        assertThat(new RedisProperties.Node("only", 6380, "", 250, "cluster", "").seeds())
                .containsExactly("only:6380");
    }
}
