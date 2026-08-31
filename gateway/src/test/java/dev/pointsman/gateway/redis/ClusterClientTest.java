package dev.pointsman.gateway.redis;

import dev.pointsman.gateway.ratelimit.CounterSlot;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.util.ArrayList;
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
 * <p>It ALSO asserts that the limits engine's real reserve script runs here. It could not, once:
 * {@code limit_rule_reserve.lua} passes several keys whose leading discriminator is the rule id,
 * so they hashed to different slots and Redis refused the script with CROSSSLOT. This test
 * asserted that refusal on purpose, so that it would start failing the day tagging landed. It
 * did. The old assertion was retired because it served its purpose, not because it broke - and
 * what replaced it is the claim the whole arc exists to support, which can only be settled
 * against a real cluster.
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
    @DisplayName("M-RESERVE-RUNS-ON-A-CLUSTER: the real reserve script, tagged keys, against three shards")
    void theRealReserveScriptRunsOnACluster() {
        StringRedisTemplate t = clusterTemplate();
        var script = new org.springframework.data.redis.core.script.DefaultRedisScript<List>();
        script.setLocation(new org.springframework.core.io.ClassPathResource("lua/limit_rule_reserve.lua"));
        script.setResultType(List.class);

        // The shape a real request produces: several counters belonging to different RULES, which
        // is what used to scatter them across slots, sharing one tenant tag. The tag is built
        // through CounterSlot rather than written by hand, so a change to the tag format that
        // broke co-location would break this too.
        String tag = CounterSlot.tagFor(UUID.randomUUID(), UUID.randomUUID());
        List<String> keys = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            keys.add("rl:tb:" + CounterSlot.tagged(tag, "limitrule:rule" + i) + ":-:-");
        }
        List<String> args = new ArrayList<>();
        args.add(Long.toString(System.currentTimeMillis()));
        for (int i = 0; i < keys.size(); i++) {
            args.addAll(List.of("tb", "rpm", "1", "1000", "1000", "60000", "1"));
        }

        // Before the tag this raised CROSSSLOT, and this test asserted that it did - deliberately,
        // so it would start failing the day tagging landed. It did, which is what retired the old
        // assertion: it served its purpose rather than broke.
        List<Long> result = t.execute(script, keys, args.toArray());

        assertThat(result).as("the script returned a verdict rather than a cross-slot refusal")
                .isNotNull().hasSizeGreaterThanOrEqualTo(4);
        assertThat(result.get(0)).as("nothing ran out: five counters of 1000, one request").isZero();
        assertThat(result.get(1)).as("the tightest rpm remaining, computed on the cluster")
                .isEqualTo(999);

        // And the counters really moved, on whichever shard owns that one slot.
        for (String k : keys) {
            assertThat(t.opsForHash().get(k, "tokens"))
                    .as("every counter in the call was written: %s", k).isNotNull();
        }
    }

    @org.junit.jupiter.api.AfterAll
    static void tearDown() throws IOException {
        if (cluster != null) {
            cluster.forEach(org.testcontainers.containers.GenericContainer::stop);
        }
    }
}
