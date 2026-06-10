package io.illg.gateway.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/**
 * Configuration for the two-tier semantic cache, bound from {@code illg.cache.*}.
 *
 * <p>Mirrors the {@code @ConfigurationProperties} record convention used by
 * {@link io.illg.gateway.config.RoutingProperties}: a top-level record with nested records and a
 * compact constructor that applies defaults, so a partial (or absent) YAML still binds cleanly.
 *
 * <pre>
 * illg:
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
 */
@ConfigurationProperties(prefix = "illg.cache")
public record CacheProperties(
        boolean enabled,
        String modelKey,
        String version,
        int minPromptChars,
        boolean allowNondeterministicSemantic,
        L1 l1,
        L2 l2,
        Map<String, ModalityConfig> modalities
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
    }

    /** L1 (Caffeine, in-process exact match). */
    public record L1(int maxSize, int ttlMinutes) {
        public L1 {
            if (maxSize <= 0)    maxSize = 10_000;
            if (ttlMinutes <= 0) ttlMinutes = 15;
        }
    }

    /** L2 (vector, semantic match). */
    public record L2(int ttlHours, double warnThreshold) {
        public L2 {
            if (ttlHours <= 0)                          ttlHours = 24;
            if (warnThreshold <= 0 || warnThreshold > 1) warnThreshold = 0.85;
        }
    }

    /** Per-modality L2 settings. */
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
}
