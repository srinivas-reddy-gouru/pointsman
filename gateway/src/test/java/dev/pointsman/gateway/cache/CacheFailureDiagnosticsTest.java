package dev.pointsman.gateway.cache;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class CacheFailureDiagnosticsTest {
    @Test void timeoutAndConnectionCausesAreClassifiedThroughWrappers() {
        assertThat(CacheFailureDiagnostics.reason(new RuntimeException(new io.lettuce.core.RedisCommandTimeoutException("private host"))))
                .isEqualTo("timeout");
        assertThat(CacheFailureDiagnostics.reason(new RuntimeException(new java.net.ConnectException("private host"))))
                .isEqualTo("connection");
        assertThat(CacheFailureDiagnostics.reason(new java.util.concurrent.RejectedExecutionException())).isEqualTo("executor_rejected");
        assertThat(CacheFailureDiagnostics.reason(new IllegalArgumentException("private payload"))).isEqualTo("other");
    }
    @Test void eachErrorStillCountsDespiteLogRateLimiting() {
        var meters = new SimpleMeterRegistry(); var diagnostics = new CacheFailureDiagnostics(meters);
        for (int i = 0; i < 3; i++) diagnostics.record("store", new RuntimeException(new java.util.concurrent.TimeoutException("secret")));
        assertThat(meters.get("gateway.cache.errors").tag("stage", "store").counter().count()).isEqualTo(3);
        assertThat(meters.get("gateway.cache.error.causes").tags("stage", "store", "reason", "timeout").counter().count()).isEqualTo(3);
        assertThat(meters.getMeters()).allSatisfy(m -> assertThat(m.getId().getTags()).noneMatch(t -> t.getValue().contains("secret")));
    }
}
