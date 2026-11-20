package dev.pointsman.gateway.redis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M-SUBSCRIPTION-REVALIDATED: a subscription that drops after coming up is noticed.
 *
 * <p><b>The bug this pins was written into the first version of the supervisor.</b> It only
 * rescheduled a container after a FAILED start, so once a subscription came up it was added to the
 * live set and never examined again. A subscription that died later - a node failover, a topology
 * change, a dropped connection the container did not recover - would have gone unnoticed
 * indefinitely while the supervisor went on reporting it live.
 *
 * <p>That is the same shape as the two wiring holes this codebase closed earlier in the week: a
 * thing that is not working looking exactly like a thing that is. Write-once health is not health.
 *
 * <p>It matters more under Redis Cluster, where the node holding a subscription can move beneath
 * it, which is why this landed before the cluster clients rather than after them.
 */
class SubscriptionRevalidationTest {

    /** A container that starts successfully, then reports itself stopped - a dropped subscription. */
    private static class DroppingContainer extends RedisMessageListenerContainer {
        private final AtomicInteger starts = new AtomicInteger();
        private volatile boolean pretendRunning;

        @Override
        public void start() {
            starts.incrementAndGet();
            pretendRunning = true;
        }

        @Override
        public boolean isRunning() {
            return pretendRunning;
        }

        void drop() {
            pretendRunning = false;
        }
    }

    @Test
    @DisplayName("M-SUBSCRIPTION-REVALIDATED: a dropped subscription leaves the live set and is retried")
    void aDroppedSubscriptionIsNoticedAndRetried() throws Exception {
        DroppingContainer container = new DroppingContainer();
        RedisSubscriptionSupervisor supervisor =
                new RedisSubscriptionSupervisor(Map.of("droppy", container));

        supervisor.start();
        assertThat(supervisor.liveSubscriptions())
                .as("it comes up, so it is live").containsExactly("droppy");
        assertThat(container.starts.get()).isEqualTo(1);

        // The subscription dies underneath us - the case the write-once version could not see.
        container.drop();

        // Drive the re-check directly rather than waiting 30 seconds of wall clock.
        java.lang.reflect.Method recheck =
                RedisSubscriptionSupervisor.class.getDeclaredMethod("recheckAll");
        recheck.setAccessible(true);
        recheck.invoke(supervisor);

        assertThat(container.starts.get())
                .as("the supervisor must re-attempt a subscription that stopped running, not assume "
                        + "that once-live means always-live").isEqualTo(2);
        assertThat(supervisor.liveSubscriptions())
                .as("and it comes back live once the re-attempt succeeds").containsExactly("droppy");

        supervisor.stop();
    }
}
