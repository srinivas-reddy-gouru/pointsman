package dev.pointsman.gateway.cache.embed;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MiniLmWindowCheckTest {
    @Test
    void overLimitInputBypassesNativeCountingWithoutTruncation() {
        AtomicInteger calls = new AtomicInteger();
        var check = new MiniLmWindowCheck(32, 1, 512, text -> { calls.incrementAndGet(); return 1; });
        assertThat(check.fits("x".repeat(33))).isFalse();
        assertThat(calls).hasValue(0);
        assertThat(check.fits("x".repeat(32))).isTrue();
        assertThat(calls).hasValue(1);
    }

    @Test
    void boundsUseUtf16CodeUnitsAndStillEnforceTheActualTokenWindow() {
        var check = new MiniLmWindowCheck(4, 1, 512, text -> text.equals("over") ? 513 : 512);
        assertThat(check.fits("😀😀")).isTrue();
        assertThat(check.fits("😀😀a")).isFalse();
        assertThat(check.fits("over")).isFalse();
    }

    @Test
    void busyCheckSkipsWithoutWaitingOrCallingTheNativeCounter() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        var check = new MiniLmWindowCheck(32, 1, 512, text -> {
            calls.incrementAndGet(); entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test latch timed out");
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new RuntimeException(e); }
            return 1;
        });
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> check.fits("first"));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            var second = executor.submit(() -> check.fits("second"));
            assertThat(second.get(1, TimeUnit.SECONDS)).isFalse();
            assertThat(calls).hasValue(1);
            assertThat(check.active()).as("one check holds the only slot").isEqualTo(1);
            assertThat(check.busy()).as("the skipped check is counted (gate 3, Q03.02)").isEqualTo(1);
            release.countDown();
            assertThat(first.get(2, TimeUnit.SECONDS)).isTrue();
            assertThat(check.fits("next")).isTrue();
            assertThat(check.active()).as("the slot is back").isZero();
            assertThat(check.fits("x".repeat(33))).isFalse();
            assertThat(check.busy()).as("an over-limit input is not a busy skip").isEqualTo(1);
        } finally { release.countDown(); executor.shutdownNow(); }
    }

    @Test
    void counterFailureReleasesTheSlot() {
        AtomicInteger calls = new AtomicInteger();
        var check = new MiniLmWindowCheck(32, 1, 512, text -> {
            if (calls.incrementAndGet() == 1) throw new IllegalStateException("native count failed");
            return 1;
        });
        assertThatThrownBy(() -> check.fits("first")).isInstanceOf(IllegalStateException.class);
        assertThat(check.fits("next")).isTrue();
    }

    @Test
    void invalidLimitsFailRatherThanSilentlyRemovingTheBound() {
        assertThatThrownBy(() -> new MiniLmWindowCheck(0, 1, 512, text -> 1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new MiniLmWindowCheck(32, 0, 512, text -> 1)).isInstanceOf(IllegalArgumentException.class);
    }
}
