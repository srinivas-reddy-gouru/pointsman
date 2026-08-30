package dev.pointsman.gateway.redis;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The cluster client against a REAL three-node Redis Cluster.
 *
 * <p><b>Why this cannot be a single-node test.</b> A single-node Redis accepts every cross-slot
 * operation happily - it has one slot space and no redirects - so no existing test in this estate
 * can see this class of failure at all. The client either follows the topology or it does not, and
 * only a cluster can tell you which.
 *
 * <p><b>WHAT THIS ASSERTS, AND WHAT IT DELIBERATELY DOES NOT.</b> It asserts that the client
 * connects to a cluster and follows redirects: a key written through it lands on whichever shard
 * owns the slot, and reads come back from any client regardless of which node holds it. That is the
 * client's job and it is the whole of what this slice built.
 *
 * <p>It does NOT assert that the limits engine's reserve script works on a cluster, because
 * <b>today it cannot</b>: {@code limit_rule_reserve.lua} passes several keys whose leading
 * discriminator is the rule id, so they hash to different slots and Redis refuses the script with
 * CROSSSLOT. That is the expected state until the hash-tagging slice lands, not a regression and
 * not this client's fault. A test that asserted the reserve works would be red for a reason that
 * has nothing to do with what it is testing, so the cross-slot refusal is asserted as the CURRENT
 * behaviour instead - which makes this test the thing that will notice when tagging fixes it.
 *
 * <p>Tagged {@code cluster} and excluded from the main estate: forming a cluster is minutes against
 * a suite already at fifteen, so it belongs at the push boundary rather than in every run.
 *
 * <h2>THIS TEST CANNOT RUN ON macOS, and that is an environment limit rather than a bug</h2>
 * <p>Redis Cluster answers {@code CLUSTER SLOTS} with the nodes' own addresses, which on a bridge
 * network are container IPs like {@code 172.18.0.3}. A client discovers those and connects to them
 * directly. On Linux, where Docker's bridge is routable from the host, that works. On macOS under
 * Docker Desktop or colima it does not - only published ports are reachable - so a host-run client
 * discovers a topology it cannot dial and fails with "Unable to connect to Redis" no matter how
 * correctly it is configured. Verified on this machine: a container IP is unreachable while its
 * mapped port answers.
 *
 * <p>The usual workaround, {@code cluster-announce-ip}, does not rescue it either: announcing a
 * host-reachable address breaks the node-to-node gossip, because each node would then try to reach
 * its peers at an address that resolves to itself from inside the container.
 *
 * <p>So this runs in Linux CI and is skipped locally. {@code ClusterConfigTest} covers what can be
 * checked without a cluster - that the right Spring Data configuration is built and that an unknown
 * mode refuses - but the behaviour only a cluster can demonstrate needs this.
 *
 * <p><b>Result of the first CI run, 2026-08-30:</b> {@code theClientFollowsRedirects} PASSED on
 * ubuntu-latest in 53 seconds. That was the claim nobody had checked - the gateway can talk to a
 * Redis Cluster, observed rather than inferred from the fact that it compiles.
 */
@Tag("cluster")
class ClusterClientTest {

    private static final int NODES = 3;
    private static List<org.testcontainers.containers.GenericContainer<?>> cluster;
    private static List<String> seeds;

    @BeforeAll
    static void formCluster() throws Exception {
        org.testcontainers.containers.Network net = org.testcontainers.containers.Network.newNetwork();
        cluster = new java.util.ArrayList<>();
        for (int i = 0; i < NODES; i++) {
            var c = new org.testcontainers.containers.GenericContainer<>("redis:8-alpine")
                    .withNetwork(net)
                    .withNetworkAliases("rnode" + i)
                    .withExposedPorts(6379)
                    .withCommand("redis-server", "--cluster-enabled", "yes",
                            "--cluster-node-timeout", "5000", "--appendonly", "no");
            c.start();
            cluster.add(c);
        }
        StringBuilder create = new StringBuilder("redis-cli --cluster create");
        for (var c : cluster) {
            create.append(' ')
                  .append(c.getCurrentContainerInfo().getNetworkSettings()
                           .getNetworks().values().iterator().next().getIpAddress())
                  .append(":6379");
        }
        create.append(" --cluster-yes");
        cluster.get(0).execInContainer("sh", "-c", create.toString());
        // Slot assignment gossip settles in well under this; the cluster reports state:ok first.
        for (int i = 0; i < 30; i++) {
            var info = cluster.get(0).execInContainer("redis-cli", "cluster", "info");
            if (info.getStdout().contains("cluster_state:ok")) {
                break;
            }
            Thread.sleep(1000);
        }
        seeds = cluster.stream()
                .map(c -> c.getHost() + ":" + c.getMappedPort(6379))
                .toList();
    }

    private static StringRedisTemplate clusterTemplate() {
        RedisProperties props = new RedisProperties(true,
                new RedisProperties.Node("ignored", 0, "", 2000, "cluster", String.join(",", seeds)),
                new RedisProperties.Node("ignored", 0, "", 2000, "cluster", String.join(",", seeds)),
                new RedisProperties.Pool(8, 4, 0, 1000));
        LettuceConnectionFactory f = new RedisConfig().counterConnectionFactory(props);
        f.afterPropertiesSet();
        StringRedisTemplate t = new StringRedisTemplate(f);
        t.afterPropertiesSet();
        return t;
    }

    @Test
    @DisplayName("the client follows the cluster topology: keys land on their owning shard and read back")
    void theClientFollowsRedirects() {
        StringRedisTemplate t = clusterTemplate();
        // Twenty keys with no shared hash tag spread across all three shards, so most of these
        // writes are redirects the client has to follow. A standalone client would MOVED on them.
        for (int i = 0; i < 20; i++) {
            t.opsForValue().set("spread:" + i, "v" + i);
        }
        for (int i = 0; i < 20; i++) {
            assertThat(t.opsForValue().get("spread:" + i))
                    .as("a standalone client against a cluster reads back only the keys that happen "
                            + "to live on the node it connected to").isEqualTo("v" + i);
        }
    }

    @Test
    @DisplayName("CURRENT STATE: a multi-key script across slots is refused, as expected until tagging")
    void crossSlotScriptIsRefusedToday() {
        StringRedisTemplate t = clusterTemplate();
        String a = "untagged:" + UUID.randomUUID();
        String b = "untagged:" + UUID.randomUUID();
        var script = new org.springframework.data.redis.core.script.DefaultRedisScript<Long>(
                "redis.call('SET', KEYS[1], '1'); redis.call('SET', KEYS[2], '1'); return 1", Long.class);

        // This is the reserve script's shape: several keys, no shared tag. Redis refuses it, which
        // is why the hash-tagging slice exists. Asserting it here means this test starts failing
        // the day tagging lands - which is exactly when someone should come back and change it.
        // hasStackTraceContaining, not hasMessageContaining: Spring Data wraps the Lettuce error
        // as RedisSystemException("Error in execution") and the CROSSSLOT text survives only on
        // the cause. The first version of this assertion checked the top-level message and failed
        // on a run where the refusal had happened exactly as intended - the assertion was wrong,
        // not the behaviour.
        assertThatThrownBy(() -> t.execute(script, List.of(a, b)))
                .as("until limit_rule_reserve.lua's keys share a hash tag, a cluster refuses it")
                .hasStackTraceContaining("CROSSSLOT");
    }

    @org.junit.jupiter.api.AfterAll
    static void tearDown() throws IOException {
        if (cluster != null) {
            cluster.forEach(org.testcontainers.containers.GenericContainer::stop);
        }
    }
}
