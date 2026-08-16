package dev.pointsman.gateway.routing;

import org.junit.jupiter.api.Test;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** Unit tests for {@link DeploymentRegistry} — in-flight counting and success-only EWMA latency. */
class DeploymentRegistryTest {

    private final DeploymentRegistry registry = new DeploymentRegistry();

    @Test
    void unknownDeploymentReportsZeroInFlightAndNoLatency() {
        assertThat(registry.inFlight("openai:gpt-4o-mini")).isZero();
        assertThat(registry.latencyMillis("openai:gpt-4o-mini")).isEmpty();
    }

    @Test
    void startedAndFinishedTrackInFlight() {
        registry.started("openai:gpt-4o-mini");
        registry.started("openai:gpt-4o-mini");
        assertThat(registry.inFlight("openai:gpt-4o-mini")).isEqualTo(2);

        registry.finished("openai:gpt-4o-mini", 100, true);
        assertThat(registry.inFlight("openai:gpt-4o-mini")).isEqualTo(1);
    }

    @Test
    void firstSampleSeedsTheEwmaExactly() {
        registry.started("a:m");
        registry.finished("a:m", 200, true);
        assertThat(registry.latencyMillis("a:m")).hasValue(200.0);
    }

    @Test
    void laterSamplesAreSmoothedTowardsRecentCalls() {
        registry.finished("a:m", 200, true);   // seed = 200
        registry.finished("a:m", 1200, true);  // 0.3*1200 + 0.7*200 = 500

        assertThat(registry.latencyMillis("a:m").getAsDouble()).isCloseTo(500.0, within(1e-6));
    }

    @Test
    void failedCallsReleaseTheSlotButDoNotPolluteLatency() {
        registry.started("a:m");
        registry.finished("a:m", 5, false);    // a fast failure must NOT make the deployment look fast

        assertThat(registry.inFlight("a:m")).isZero();          // slot released
        assertThat(registry.latencyMillis("a:m")).isEmpty();    // latency untouched
    }

    @Test
    void deploymentsAreTrackedIndependently() {
        registry.started("openai:gpt-4o-mini");
        registry.started("anthropic:claude-haiku-4-5");
        registry.finished("anthropic:claude-haiku-4-5", 300, true);

        assertThat(registry.inFlight("openai:gpt-4o-mini")).isEqualTo(1);
        assertThat(registry.inFlight("anthropic:claude-haiku-4-5")).isZero();
        assertThat(registry.latencyMillis("openai:gpt-4o-mini")).isEmpty();
        assertThat(registry.latencyMillis("anthropic:claude-haiku-4-5")).hasValue(300.0);
    }

    @Test
    void inFlightNeverGoesNegativeOnAnUnmatchedFinish() {
        registry.finished("a:m", 10, true);   // no prior start — must clamp at zero
        assertThat(registry.inFlight("a:m")).isZero();
    }

    @Test
    void inFlightIsAccurateUnderConcurrentStartsAndFinishes() throws InterruptedException {
        int threads = 16;
        int perThread = 1000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicInteger started = new AtomicInteger();
        try {
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    for (int i = 0; i < perThread; i++) {
                        registry.started("a:m");
                        started.incrementAndGet();
                        registry.finished("a:m", 10, true);
                    }
                });
            }
            pool.shutdown();
            assertThat(pool.awaitTermination(30, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }
        assertThat(started.get()).isEqualTo(threads * perThread);
        assertThat(registry.inFlight("a:m")).isZero();   // every start was matched by a finish
    }
}
