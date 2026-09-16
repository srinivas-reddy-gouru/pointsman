package dev.pointsman.gateway.config;

import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** Review of the 15 September stores smoke: fixed-delay jobs on one scheduler thread waited for each other. No Spring
 *  context; the scheduler the configuration builds is exercised directly. */
class SchedulingConfigTest {

    @Test
    void aBlockedFixedDelayJobDoesNotStopTheOthers() {
        ThreadPoolTaskScheduler scheduler = SchedulingConfig.scheduler(4);
        scheduler.initialize();
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger otherRuns = new AtomicInteger();
        try {
            scheduler.scheduleWithFixedDelay(() -> {
                try {
                    release.await(30, TimeUnit.SECONDS);   // a job stuck on slow I/O
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, Duration.ofMillis(10));
            scheduler.scheduleWithFixedDelay(otherRuns::incrementAndGet, Duration.ofMillis(10));
            await().atMost(Duration.ofSeconds(5)).until(() -> otherRuns.get() >= 5);
            assertThat(otherRuns.get()).as("another fixed-delay job kept running").isGreaterThanOrEqualTo(5);
        } finally {
            release.countDown();
            scheduler.shutdown();
        }
    }

    @Test
    void aPoolTooSmallToIsolateAJobIsRefused() {
        assertThatThrownBy(() -> SchedulingConfig.scheduler(1)).isInstanceOf(IllegalArgumentException.class);
    }
}
