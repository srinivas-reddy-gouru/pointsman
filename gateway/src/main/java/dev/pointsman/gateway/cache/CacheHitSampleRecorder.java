package dev.pointsman.gateway.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/**
 * Persists {@link CacheHitSample} rows off the request hot path — the same {@link Async} fail-safe
 * posture as the usage recorder: sampling must never inflate the cache-hit latency it exists to
 * measure, and a persistence failure is logged and swallowed, never propagated to the served hit.
 */
@Component
public class CacheHitSampleRecorder {

    private static final Logger log = LoggerFactory.getLogger(CacheHitSampleRecorder.class);

    private final CacheHitSampleRepository samples;

    public CacheHitSampleRecorder(CacheHitSampleRepository samples) {
        this.samples = samples;
    }

    @Async
    public void record(CacheHitSample sample) {
        try {
            samples.save(sample);
        } catch (Exception e) {
            log.warn("Cache-hit sample write failed (non-fatal): {}", e.getMessage());
        }
    }
}
