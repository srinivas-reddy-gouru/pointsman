package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.exception.TokenizerBusyException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

class TokenizerAdmissionTest {
    @Test void freeCapacityDoesNotNeedAQueue() {
        var active = new Semaphore(1, true);
        var gate = new TokenizerAdmission(active, 0, 0);
        gate.acquire();
        assertThat(active.availablePermits()).isZero();
        assertThatThrownBy(gate::acquire).isInstanceOf(TokenizerBusyException.class);
        active.release(); gate.acquire();
        assertThat(active.availablePermits()).isZero();
    }

    @Test void aShortBurstWaitsForCapacityButExcessWaitersAreRefused() throws Exception {
        var active = new Semaphore(0, true);
        var gate = new TokenizerAdmission(active, 1, 5000);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var pending = executor.submit(gate::acquire);
            await().atMost(java.time.Duration.ofSeconds(2)).until(active::hasQueuedThreads);
            assertThatThrownBy(gate::acquire).isInstanceOf(TokenizerBusyException.class);
            active.release();
            pending.get(2, TimeUnit.SECONDS);
            assertThat(active.availablePermits()).isZero();
        } finally { executor.shutdownNow(); }
    }

    @Test void timeoutDoesNotMintCapacityOrLoseAWaitingSlot() {
        var active = new Semaphore(0, true);
        var gate = new TokenizerAdmission(active, 1, 1);
        assertThatThrownBy(gate::acquire).isInstanceOf(TokenizerBusyException.class);
        assertThat(active.availablePermits()).isZero();
        assertThat(active.hasQueuedThreads()).isFalse();
        assertThat(((Semaphore) org.springframework.test.util.ReflectionTestUtils.getField(gate, "waiting"))
                .availablePermits()).isEqualTo(1);
        active.release(); gate.acquire();
        assertThat(active.availablePermits()).isZero();
    }

    @Test void interruptionRefusesAndPreservesInterruptStatus() throws Exception {
        var active = new Semaphore(0, true);
        var gate = new TokenizerAdmission(active, 1, 5000);
        var interrupted = new AtomicBoolean();
        var refused = new AtomicBoolean();
        var worker = new Thread(() -> {
            try { gate.acquire(); }
            catch (TokenizerBusyException expected) {
                refused.set(true); interrupted.set(Thread.currentThread().isInterrupted());
            }
        });
        try {
            worker.start();
            await().atMost(java.time.Duration.ofSeconds(2)).until(active::hasQueuedThreads);
            worker.interrupt(); worker.join(2000);
            assertThat(worker.isAlive()).isFalse();
            assertThat(refused).isTrue(); assertThat(interrupted).isTrue();
            assertThat(active.availablePermits()).isZero();
            // A new waiter must be admitted after the interrupted wait leaves.
            var executor = Executors.newSingleThreadExecutor();
            try {
                var next = executor.submit(gate::acquire);
                await().atMost(java.time.Duration.ofSeconds(2)).until(active::hasQueuedThreads);
                active.release(); next.get(2, TimeUnit.SECONDS);
            } finally { executor.shutdownNow(); }
        } finally { worker.interrupt(); worker.join(2000); }
    }

    @Test void zeroWaitOrZeroQueueRestoresImmediateRefusal() {
        assertThatThrownBy(new TokenizerAdmission(new Semaphore(0), 1, 0)::acquire)
                .isInstanceOf(TokenizerBusyException.class);
        assertThatThrownBy(new TokenizerAdmission(new Semaphore(0), 0, 5000)::acquire)
                .isInstanceOf(TokenizerBusyException.class);
    }

    @Test void invalidSettingsFailBeforeAdmission() {
        assertThatThrownBy(() -> new TokenizerAdmission(new Semaphore(1), -1, 25))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TokenizerAdmission(new Semaphore(1), 16, -1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void refusalHasAStableRetryableWireCode() {
        var exception = new TokenizerBusyException();
        assertThat(exception.getHttpStatus()).isEqualTo(503);
        assertThat(exception.getCode()).isEqualTo("tokenizer_busy");
        assertThat(exception.isRetryable()).isTrue();
    }

    /** v1 qualification gate 3 (Q03.02): the admission's state is observable and returns to zero when work ends. */
    @Test void activeWaitingAndRefusalsAreCountedAndReturnToZero() throws Exception {
        var active = new Semaphore(1, true);
        var gate = new TokenizerAdmission(active, 1, 5000);
        gate.acquire();
        assertThat(gate.active()).isEqualTo(1);
        var executor = Executors.newSingleThreadExecutor();
        try {
            var pending = executor.submit(gate::acquire);
            await().atMost(java.time.Duration.ofSeconds(2)).until(() -> gate.waiting() == 1);
            assertThatThrownBy(gate::acquire).isInstanceOf(TokenizerBusyException.class);
            assertThat(gate.refused()).isEqualTo(1);
            active.release();
            pending.get(2, TimeUnit.SECONDS);
            assertThat(gate.waiting()).isZero();
            assertThat(gate.active()).isEqualTo(1);
            active.release();
            assertThat(gate.active()).isZero();
        } finally { executor.shutdownNow(); }
    }

    @Test void theEstimatorPublishesTheAdmissionState() {
        var metrics = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var estimator = new TokenEstimator(4096, "estimate", null, 2, 16, 25);
        estimator.registerAdmissionMetrics(metrics);
        assertThat(metrics.get("pointsman.tokens.admission.active").gauge().value()).isZero();
        assertThat(metrics.get("pointsman.tokens.admission.waiting").gauge().value()).isZero();
        assertThat(metrics.get("pointsman.tokens.admission.refused").functionCounter().count()).isZero();
    }
}
