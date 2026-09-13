package dev.pointsman.gateway.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Map;

/**
 * Configuration for the two-tier semantic cache, bound from {@code pointsman.cache.*}.
 *
 * <p>Mirrors the {@code @ConfigurationProperties} record convention used by
 * {@link dev.pointsman.gateway.config.RoutingProperties}: a top-level record with nested records and a
 * compact constructor that applies defaults, so a partial (or absent) YAML still binds cleanly.
 *
 * <pre>
 * pointsman:
 *   cache:
 *     enabled: true
 *     model-key: exact            # exact | family
 *     version: v1                 # key salt; bump to invalidate everything
 *     min-prompt-chars: 20
 *     allow-nondeterministic-semantic: false
 *     l1: { max-size: 10000, ttl-minutes: 15 }
 *     l2: { ttl-hours: 24, warn-threshold: 0.85 }
 *     modalities:
 *       text: { enabled: true, threshold: 0.92, embedder: hashing-text-v1 }
 * </pre>
 *
 * <p>Note: {@code modalities.<m>.embedder} and {@code phash} bind but are read by nothing; embedder
 * selection is {@code pointsman.cache.embedder} (see {@code CacheBackendConfig}).
 */
@ConfigurationProperties(prefix = "pointsman.cache")
public record CacheProperties(
        boolean enabled,
        String modelKey,
        String version,
        int minPromptChars,
        boolean allowNondeterministicSemantic,
        L1 l1,
        L2 l2,
        Map<String, ModalityConfig> modalities,
        Map<String, Integer> modelTtlHours
) {

    public CacheProperties {
        if (modelKey == null || modelKey.isBlank()) modelKey = "exact";
        if (version == null || version.isBlank())   version  = "v1";
        if (minPromptChars <= 0)                     minPromptChars = 20;
        if (l1 == null)                              l1 = new L1(10_000, 15);
        if (l2 == null)                              l2 = new L2(24, 0.85);
        if (modalities == null || modalities.isEmpty()) {
            modalities = Map.of("text", new ModalityConfig(true, 0.92, "hashing-text-v1", false));
        }
        if (modelTtlHours == null) modelTtlHours = Map.of();
    }

    /** L1 (Caffeine, in-process exact match). */
    public record L1(
            @org.springframework.boot.context.properties.bind.DefaultValue("10000") int maxSize,
            @org.springframework.boot.context.properties.bind.DefaultValue("15") int ttlMinutes,
            @org.springframework.boot.context.properties.bind.DefaultValue("67108864") long maxWeightBytes,
            @org.springframework.boot.context.properties.bind.DefaultValue("4096") int minEntryWeightBytes,
            @org.springframework.boot.context.properties.bind.DefaultValue("1024") int entryOverheadBytes) {
        public L1(int maxSize, int ttlMinutes) { this(maxSize, ttlMinutes, 64L * 1024 * 1024, 4096, 1024); }

        @org.springframework.boot.context.properties.bind.ConstructorBinding
        public L1 {
            if (maxSize < 1 || ttlMinutes < 1 || maxWeightBytes < 1
                    || minEntryWeightBytes < 1 || entryOverheadBytes < 0)
                throw new IllegalArgumentException("pointsman.cache.l1 limits must be positive; entry-overhead-bytes may be zero");
            if (minEntryWeightBytes > maxWeightBytes)
                throw new IllegalArgumentException("pointsman.cache.l1.min-entry-weight-bytes must not exceed max-weight-bytes");
        }

        /** Caffeine accepts a weight bound OR an entry bound. The per-entry floor enforces both. */
        public long effectiveMaxWeightBytes() {
            return Math.min(maxWeightBytes, (long) maxSize * minEntryWeightBytes);
        }
    }

    /** L2 (vector, semantic match). */
    public record L2(int ttlHours, double warnThreshold) {
        public L2 {
            if (ttlHours <= 0)                          ttlHours = 24;
            if (warnThreshold <= 0 || warnThreshold > 1) warnThreshold = 0.85;
        }
    }

    /** Per-modality L2 settings. Only {@code enabled} and {@code threshold} are read; {@code embedder}
     *  and {@code phash} are currently unread - embedder selection is {@code pointsman.cache.embedder}. */
    public record ModalityConfig(boolean enabled, double threshold, String embedder, boolean phash) {
        public ModalityConfig {
            if (threshold <= 0 || threshold > 1) threshold = 0.92;
            if (embedder == null || embedder.isBlank()) embedder = "default";
        }
    }

    // ── lookup helpers ────────────────────────────────────────────────────────────

    /** Per-modality cosine threshold, defaulting to 0.92 when unconfigured. */
    public double thresholdFor(Modality m) {
        ModalityConfig c = modalities.get(m.token());
        return c != null ? c.threshold() : 0.92;
    }

    /** Whether L2 is enabled for the given modality (default: only TEXT). */
    public boolean modalityEnabled(Modality m) {
        ModalityConfig c = modalities.get(m.token());
        return c != null ? c.enabled() : m == Modality.TEXT;
    }

    /**
     * L2 lifetime for a given model: the per-model override from {@code model-ttl-hours} if present
     * and positive, otherwise the global {@code l2.ttl-hours}. Lets volatile models cache briefly
     * (e.g. a "latest-news" model at 1h) while stable ones live longer — the adaptive-TTL knob.
     */
    public Duration l2TtlFor(String model) {
        Integer override = model == null ? null : modelTtlHours.get(model);
        int hours = (override != null && override > 0) ? override : l2.ttlHours();
        return Duration.ofHours(hours);
    }
}
