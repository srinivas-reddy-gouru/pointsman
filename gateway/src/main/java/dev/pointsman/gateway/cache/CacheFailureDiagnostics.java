package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.observability.RateLimitedLog;
import io.micrometer.core.instrument.MeterRegistry;

/** Error totals retain their old meaning; the extra bounded vocabulary explains failures without logging payloads. */
final class CacheFailureDiagnostics {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(CacheFailureDiagnostics.class);
    private final MeterRegistry meters;
    private final RateLimitedLog rate = new RateLimitedLog(60_000);
    CacheFailureDiagnostics(MeterRegistry meters) { this.meters = meters; }

    void record(String stage, Throwable failure) {
        if (!("lookup".equals(stage) || "store".equals(stage))) throw new IllegalArgumentException("invalid cache error stage");
        String reason = reason(failure);
        meters.counter("gateway.cache.errors", "stage", stage).increment();
        meters.counter("gateway.cache.error.causes", "stage", stage, "reason", reason).increment();
        String suffix = rate.allow(stage + ":" + reason);
        if (suffix != null) log.warn("cache operation failed: stage={} reason={}{}", stage, reason, suffix);
    }

    static String reason(Throwable failure) {
        for (int depth = 0; failure != null && depth < 16; depth++, failure = failure.getCause()) {
            if (failure instanceof java.util.concurrent.TimeoutException
                    || failure instanceof io.lettuce.core.RedisCommandTimeoutException) return "timeout";
            if (failure instanceof java.net.ConnectException
                    || failure instanceof io.lettuce.core.RedisConnectionException) return "connection";
            if (failure instanceof java.util.concurrent.RejectedExecutionException) return "executor_rejected";
            if (failure instanceof com.fasterxml.jackson.core.JsonProcessingException) return "serialization";
        }
        return "other";
    }
}
