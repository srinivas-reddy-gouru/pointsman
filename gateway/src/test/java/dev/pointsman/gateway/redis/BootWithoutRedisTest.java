package dev.pointsman.gateway.redis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M-BOOT-WITHOUT-REDIS: the gateway starts when Redis is not there.
 *
 * <p><b>This assertion did not exist, which is why the opposite shipped.</b> Both pub/sub listener
 * containers auto-started with the Spring context, and
 * {@code RedisMessageListenerContainer.start()} throws when it cannot subscribe. A thrown
 * lifecycle start fails the context, so an instance whose Redis was slow, restarting, or briefly
 * unreachable at boot did not come up at all - it did not come up degraded, it did not come up
 * serving from Postgres, it did not come up.
 *
 * <p>Adding a 250ms command budget to the cache endpoint made that reliably reproducible and the
 * estate caught it. The budget did not create the defect: a Redis restart overlapping a gateway
 * restart would always have done the same thing, silently, and been attributed to something else.
 *
 * <p><b>What the gateway does instead now.</b> It starts. The subscriptions are attempted in the
 * background and retried with jitter until they connect. Until they do, the identity L1 and the
 * registry snapshot hold entries until their TTL expires rather than being invalidated promptly -
 * a staleness cost, not a serving one, and it is announced at WARN with that consequence spelled
 * out rather than as a bare subscribe failure.
 *
 * <p>The counter endpoint is pointed at the same dead port on purpose: the limits engine, cooldowns
 * and the outbound tallies must all reach their fail-open or fail-closed postures at boot rather
 * than preventing one.
 */
@SpringBootTest(properties = {
        "pointsman.redis.enabled=true",
        // Port 1 is privileged and never listening, so this is a connection refused rather than a
        // hang - the boot-time case this test is about.
        "pointsman.redis.cache.host=127.0.0.1",
        "pointsman.redis.cache.port=1",
        "pointsman.redis.counter.host=127.0.0.1",
        "pointsman.redis.counter.port=1",
        "pointsman.test.context-fork=boot-without-redis",
})
@ActiveProfiles("test")
class BootWithoutRedisTest {

    @Autowired(required = false)
    RedisSubscriptionSupervisor supervisor;

    @Test
    @DisplayName("M-BOOT-WITHOUT-REDIS: an unreachable Redis degrades the gateway, it does not stop it")
    void theContextStartsWithoutRedis() {
        // Reaching this line at all is the assertion: @SpringBootTest fails the test if the context
        // cannot be built, and before the supervisor existed it could not be.
        assertThat(supervisor).as(
                "the supervisor owns starting the subscriptions; without it the listener containers "
                + "auto-start and take the context down when Redis is unreachable").isNotNull();

        assertThat(supervisor.degradedSubscriptions()).as(
                "and it must SAY it is degraded rather than looking identical to working - the two "
                + "silent wiring holes this codebase just closed were exactly that shape")
                .isNotEmpty();
    }
}
