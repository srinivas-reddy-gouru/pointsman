package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.config.RoutingProperties.ProviderRateLimit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The outbound tally is a LIMIT, not an advisory cache, so it has to be shared.
 *
 * <p>The defect these pin. {@code ProviderHealthRegistry} held its request and token tallies in an
 * instance-local map. With N gateways behind a load balancer each one saw 1/N of the outbound
 * traffic, so every limit computed from those tallies under-counted by a factor of N: a
 * per-provider ceiling configured to predict a vendor 429 predicted at N times the real number and
 * never fired, the per-member ceilings from Arc G phase 4 did the same, and
 * {@code RateLimitAwareStrategy} ranked candidates on a fraction of the truth. That last one had
 * just been corrected to rank by absolute headroom, and an under-counted tally silently undid the
 * correction.
 *
 * <p>This is the class of defect this codebase spends its time removing: a limit that does not
 * limit, and says nothing while not limiting. Losing a session-affinity pin costs a cache miss;
 * losing half a tally costs money at a vendor.
 */
@Testcontainers
class ProviderTallySharedTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private static StringRedisTemplate template() {
        LettuceConnectionFactory f = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration(REDIS.getHost(), REDIS.getMappedPort(6379)));
        f.afterPropertiesSet();
        StringRedisTemplate t = new StringRedisTemplate(f);
        t.afterPropertiesSet();
        return t;
    }

    private static RoutingProperties props(Map<String, ProviderRateLimit> limits) {
        return new RoutingProperties(List.of(), null, Map.of(), null, null, null, false, limits);
    }

    /**
     * M-TALLY-SHARED, the non-negotiable one: two instances, one tally.
     *
     * <p>Fails against the instance-local implementation, which is the whole point - each registry
     * answers only for the traffic it personally saw, so neither sees 300 and the limit that reads
     * this number is wrong by the instance count.
     */
    @Test
    @DisplayName("M-TALLY-SHARED: a second instance's traffic counts toward the first instance's tally")
    void twoInstancesShareOneTally() {
        StringRedisTemplate t = template();
        String provider = "vendor-" + UUID.randomUUID();
        ProviderHealthRegistry a = new ProviderHealthRegistry(props(Map.of()), Optional.of(t));
        ProviderHealthRegistry b = new ProviderHealthRegistry(props(Map.of()), Optional.of(t));

        a.recordOutbound(provider, 100, 0);
        b.recordOutbound(provider, 100, 0);
        b.recordOutbound(provider, 100, 0);

        assertThat(a.getCurrentTpm(provider))
                .as("instance A must see the tokens instance B sent, or the ceiling is wrong by the "
                        + "number of gateways behind the load balancer")
                .isEqualTo(300L);
        assertThat(b.getCurrentTpm(provider)).as("and symmetrically from B").isEqualTo(300L);
        assertThat(a.getCurrentRpm(provider)).as("requests share the same fate as tokens").isEqualTo(3L);
    }

    /**
     * M-TALLY-BOTH-KEYS: the two-fact property Arc G phase 4 built deliberately.
     *
     * <p>The provider-name tally is a TOTAL across every credential; the member tally is one key's
     * own consumption. Re-keying the single tally to the member instead of adding one would zero
     * every provider-name lookup silently - the quota filter would stop excluding anything and the
     * usage strategy would rank every provider infinitely roomy. A shared store is exactly where
     * that simplification would look tempting again, so it is pinned here rather than trusted.
     */
    @Test
    @DisplayName("M-TALLY-BOTH-KEYS: one call moves the provider total AND the member tally")
    void bothKeysSurviveTheMoveToRedis() {
        StringRedisTemplate t = template();
        String provider = "vendor-" + UUID.randomUUID();
        String member = UUID.randomUUID().toString();
        ProviderHealthRegistry a = new ProviderHealthRegistry(props(Map.of()), Optional.of(t));
        ProviderHealthRegistry b = new ProviderHealthRegistry(props(Map.of()), Optional.of(t));

        a.recordOutbound(provider, member, 40, 10);
        b.recordOutbound(provider, member, 40, 10);

        assertThat(a.getCurrentTpm(provider))
                .as("the provider total is every credential's traffic, shared across instances")
                .isEqualTo(100L);
        assertThat(b.memberTpm(member))
                .as("the member tally is this one key's consumption, also shared")
                .isEqualTo(100L);
        assertThat(a.memberTpm(UUID.randomUUID().toString()))
                .as("and it is keyed by member, not smeared across all of them")
                .isZero();
    }

    /**
     * M-TALLY-FAIL-OPEN: Redis down must not stop the gateway serving.
     *
     * <p>The tally is a routing input, never an authorisation. An unreachable store degrades it to
     * what it was before this slice - instance-local and under-counting - which is worse than
     * shared and far better than refusing traffic. Same posture as the cooldown, deliberately.
     */
    @Test
    @DisplayName("M-TALLY-FAIL-OPEN: an unreachable Redis degrades to local tallies, never to an error")
    void unreachableRedisDegradesLocally() {
        LettuceConnectionFactory dead = new LettuceConnectionFactory(
                new RedisStandaloneConfiguration("127.0.0.1", 6390));   // nothing listens here
        dead.afterPropertiesSet();
        StringRedisTemplate t = new StringRedisTemplate(dead);
        t.afterPropertiesSet();
        String provider = "vendor-" + UUID.randomUUID();
        ProviderHealthRegistry r = new ProviderHealthRegistry(
                props(Map.of(provider, new ProviderRateLimit(1000, 100))), Optional.of(t));

        r.recordOutbound(provider, 50, 0);

        assertThat(r.getCurrentTpm(provider)).as("the local fallback still counts").isEqualTo(50L);
        assertThat(r.isAvailable(provider, 10)).as("and the gateway keeps serving").isTrue();
    }
}
