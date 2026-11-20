package dev.pointsman.gateway.routing.jev;

import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicLong;
import static org.assertj.core.api.Assertions.*;

class JevAdmissionTest {
    @Test void concurrentLimitRefusesWithoutQueueAndFinishingReleasesIt() {
        var a = new JevAdmission(JevRoutingTest.properties("max-concurrent", "1"), () -> 0);
        var first = a.enter();assertThat(first.ticket()).isNotNull();
        assertThat(a.enter().refusal()).isEqualTo("capacity");
        a.finish(first.ticket(), true);assertThat(a.enter().ticket()).isNotNull();
    }
    @Test void rollingRateLimitExpiresAtBoundary() {
        var time = new AtomicLong();var a = new JevAdmission(JevRoutingTest.properties("requests-per-minute", "1"), time::get);
        a.finish(a.enter().ticket(), true);assertThat(a.enter().refusal()).isEqualTo("rate_limit");
        time.set(59_999_999_999L);assertThat(a.enter().refusal()).isEqualTo("rate_limit");
        time.incrementAndGet();assertThat(a.enter().ticket()).isNotNull();
    }
    @Test void failedCallsStillConsumeLifetimeBudget() {
        var a = new JevAdmission(JevRoutingTest.properties("max-calls-per-process", "1"), () -> 0);
        a.finish(a.enter().ticket(), false);assertThat(a.enter().refusal()).isEqualTo("call_limit");
    }
    @Test void onlyOneHalfOpenProbeAndItsFailureRestartsCooldown() {
        var time = new AtomicLong();var a = new JevAdmission(JevRoutingTest.properties("breaker-failures", "1", "breaker-open-ms", "10"), time::get);
        a.finish(a.enter().ticket(), false);assertThat(a.enter().refusal()).isEqualTo("circuit_open");
        time.set(10_000_000);var probe = a.enter().ticket();assertThat(probe.probe()).isTrue();
        assertThat(a.enter().refusal()).isEqualTo("circuit_open");a.finish(probe, false);
        assertThat(a.enter().refusal()).isEqualTo("circuit_open");time.set(20_000_000);
        a.finish(a.enter().ticket(), true);assertThat(a.enter().ticket()).isNotNull();
    }
    @Test void lateHealthyCompletionCannotCloseNewerOutage() {
        var a = new JevAdmission(JevRoutingTest.properties("breaker-failures", "1"), () -> 0);
        var failed = a.enter().ticket();var old = a.enter().ticket();
        a.finish(failed, false);a.finish(old, true);assertThat(a.enter().refusal()).isEqualTo("circuit_open");
    }
}
