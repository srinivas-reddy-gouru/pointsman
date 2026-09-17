package dev.pointsman.gateway.streaming;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SHUTDOWN WAITS FOR ACCEPTED ACCOUNTING WORK. A settlement in flight when the context stops is the charge of a
 * request the gateway already served; the lifecycle stop must let it finish (bounded), never cut it off.
 */
class StreamSettlementExecutorTest {

    @Test
    void stopWaitsForASettlementInFlightAndThenCloses() throws Exception {
        StreamSettlementExecutor executor = new StreamSettlementExecutor(5_000);
        executor.start();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean completed = new AtomicBoolean();
        Thread request = Thread.ofVirtual().start(() -> executor.settle(() -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException("the settlement was interrupted", e);
            }
            completed.set(true);
        }));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(executor.inFlight()).isEqualTo(1);

        AtomicLong stopReturnedAt = new AtomicLong();
        Thread stopper = Thread.ofVirtual().start(() -> {
            executor.stop();
            stopReturnedAt.set(System.nanoTime());
        });
        Thread.sleep(300);
        assertThat(stopper.isAlive()).as("stop is waiting for the settlement").isTrue();
        assertThat(completed).isFalse();

        long releasedAt = System.nanoTime();
        release.countDown();
        stopper.join(5_000);
        request.join(5_000);
        assertThat(completed).as("the settlement finished").isTrue();
        assertThat(stopReturnedAt.get()).as("and stop returned only after it").isGreaterThan(releasedAt);
        assertThat(executor.inFlight()).isZero();
        assertThat(executor.isRunning()).isFalse();
    }

    @Test
    void stopIsBoundedAndSaysWhatItLeftBehind() throws Exception {
        StreamSettlementExecutor executor = new StreamSettlementExecutor(200);
        executor.start();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> executor.settle(() -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException ignored) {
                // released below
            }
        }));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        long before = System.currentTimeMillis();
        executor.stop();
        assertThat(System.currentTimeMillis() - before).as("bounded by the configured wait").isBetween(200L, 4_000L);
        assertThat(executor.inFlight()).as("the unfinished settlement is still counted, not forgotten").isEqualTo(1);
        release.countDown();
    }

    @Test
    void itStopsInTheLastPhaseAfterTheWebServer() {
        assertThat(new StreamSettlementExecutor(1).getPhase()).isEqualTo(Integer.MAX_VALUE);
    }
}
