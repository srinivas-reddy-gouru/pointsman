package io.illg.gateway.cache;

import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.cache.content.ContentExtractor;
import io.illg.gateway.cache.content.ContentPart;
import io.illg.gateway.cache.fingerprint.Fingerprinter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Cache facade: the single entry point the controller calls. Orchestrates the read path
 * (L1 → L2) and the write path (write-through), applying the per-request opt-out, the
 * determinism gate, and the min-length guard, and emitting metrics.
 *
 * <h2>Fail open (mandatory)</h2>
 * <p>Neither {@link #lookup} nor {@link #store} ever throws to the caller. Any internal failure
 * (embed error, index error, serialisation) is swallowed, counted, and treated as a miss / no-op
 * so the request always reaches the provider. The cache improves cost/latency; it must never
 * affect correctness or availability.
 *
 * <p>Integration seam and rationale: {@code docs/semantic-cache.md} §4.4.
 */
@Service
public class CacheService {

    private static final Logger log = LoggerFactory.getLogger(CacheService.class);

    private final CacheProperties props;
    private final ContentExtractor extractor;
    private final Map<Modality, Fingerprinter> fingerprinters = new EnumMap<>(Modality.class);
    private final ExactMatchCache l1;
    private final SemanticCache l2;
    private final MeterRegistry metrics;

    public CacheService(CacheProperties props,
                        ContentExtractor extractor,
                        List<Fingerprinter> fingerprinterBeans,
                        ExactMatchCache l1,
                        SemanticCache l2,
                        MeterRegistry metrics) {
        this.props = props;
        this.extractor = extractor;
        for (Fingerprinter f : fingerprinterBeans) {
            this.fingerprinters.putIfAbsent(f.modality(), f);
        }
        this.l1 = l1;
        this.l2 = l2;
        this.metrics = metrics;
    }

    // ── Read path ─────────────────────────────────────────────────────────────────

    /**
     * Look up a cached response. Returns {@link CacheResult#miss()} when the cache is disabled,
     * the request opts out of reads, nothing matches, or any internal error occurs (fail open).
     */
    public CacheResult lookup(ChatCompletionRequest request, String tenantId, CacheControl control) {
        if (!props.enabled() || control.skipRead()) {
            return CacheResult.miss();
        }
        try {
            metrics.counter("gateway.cache.requests").increment();
            List<ContentPart> parts = extractor.extract(request);

            // L1 — exact
            String key = compositeKey(request, tenantId, parts);
            ChatCompletionResponse l1Hit = l1.get(key);
            if (l1Hit != null) {
                metrics.counter("gateway.cache.hits", "source", "HIT-L1").increment();
                recordTokensSaved(l1Hit);
                return CacheResult.l1(l1Hit);
            }

            // L2 — semantic (gated). Embeds only the non-system turns (the question being
            // paraphrased) and partitions by the answer-contract scope, so a changed system prompt,
            // model, or max_tokens can never serve a stale-contract answer.
            List<ContentPart> queryParts = extractor.extractQuery(request);
            if (l2Eligible(request, queryParts)) {
                Optional<CacheResult> l2Hit = l2.lookup(
                        queryParts, tenantId, contractScope(request), props.l2TtlFor(modelKey(request)));
                if (l2Hit.isPresent()) {
                    CacheResult r = l2Hit.get();
                    metrics.counter("gateway.cache.hits", "source", "HIT-L2").increment();
                    metrics.summary("gateway.cache.similarity_score").record(r.similarity());
                    if (r.similarity() <= props.l2().warnThreshold()) {
                        metrics.counter("gateway.cache.warn_band_hits").increment();
                    }
                    recordTokensSaved(r.response());
                    return r;
                }
            }

            metrics.counter("gateway.cache.misses").increment();
            return CacheResult.miss();

        } catch (RuntimeException e) {
            metrics.counter("gateway.cache.errors", "stage", "lookup").increment();
            log.debug("cache lookup failed (failing open to provider): {}", e.toString());
            return CacheResult.miss();
        }
    }

    // ── Write path ────────────────────────────────────────────────────────────────

    /**
     * Write-through after a provider response. No-op when the cache is disabled, the request
     * opted out of writes, the response is non-cacheable, or any internal error occurs.
     */
    public void store(ChatCompletionRequest request, ChatCompletionResponse response,
                      String tenantId, CacheControl control) {
        if (!props.enabled() || control == CacheControl.NO_STORE) {
            return;
        }
        if (!isCacheable(response)) {
            return;
        }
        try {
            List<ContentPart> parts = extractor.extract(request);

            // L1 — always (even for temperature > 0: an identical retry should still hit).
            l1.put(compositeKey(request, tenantId, parts), response);

            // L2 — only when deterministic-enough and long enough. Embeds the question turns,
            // partitions by the answer-contract scope, and uses the per-model L2 TTL.
            List<ContentPart> queryParts = extractor.extractQuery(request);
            if (l2Eligible(request, queryParts)) {
                l2.store(queryParts, tenantId, contractScope(request), props.l2TtlFor(modelKey(request)), response);
            }
        } catch (RuntimeException e) {
            metrics.counter("gateway.cache.errors", "stage", "store").increment();
            log.debug("cache store failed (ignored): {}", e.toString());
        }
    }

    // ── Invalidation (admin API) ────────────────────────────────────────────────

    /** Flush the entire cache — L1 exact and all L2 vectors + response bodies, every tenant. */
    public void invalidateAll() {
        l1.clear();
        l2.invalidateAll();
        log.info("cache invalidated: all tenants");
    }

    /**
     * Flush one tenant's L2 semantic entries. L1 is exact-keyed (opaque hash, not tenant-filterable),
     * so it is flushed wholesale — cheap and short-lived — to guarantee no stale exact hit survives.
     */
    public void invalidateTenant(String tenantId) {
        l1.clear();
        l2.invalidateTenant(tenantId);
        log.info("cache invalidated: tenant={}", tenantId);
    }

    // ── Metrics helpers ─────────────────────────────────────────────────────────

    /** Count tokens a cache hit avoided generating at the provider (the cost-savings signal). */
    private void recordTokensSaved(ChatCompletionResponse response) {
        if (response == null || response.usage() == null) {
            return;
        }
        var usage = response.usage();
        metrics.counter("gateway.cache.tokens_saved", "kind", "prompt").increment(usage.promptTokens());
        metrics.counter("gateway.cache.tokens_saved", "kind", "completion").increment(usage.completionTokens());
        metrics.counter("gateway.cache.requests_saved").increment();
    }

    // ── Gates & helpers ─────────────────────────────────────────────────────────

    /** L2 is attempted only for deterministic-enough requests above the min-length guard. */
    private boolean l2Eligible(ChatCompletionRequest request, List<ContentPart> parts) {
        return isDeterministicEnough(request) && meetsMinLength(parts);
    }

    /**
     * Determinism gate ({@code docs/semantic-cache.md} §3.4). The DTO exposes only
     * {@code temperature} today (no {@code seed}); {@code temperature == null} is treated as the
     * provider's deterministic default.
     */
    private boolean isDeterministicEnough(ChatCompletionRequest request) {
        Double t = request.temperature();
        if (t == null || t == 0.0) {
            return true;
        }
        return props.allowNondeterministicSemantic();
    }

    /** Skip L2 when every text part is shorter than {@code min-prompt-chars} (kills "ok"/"hi" collisions). */
    private boolean meetsMinLength(List<ContentPart> parts) {
        for (ContentPart p : parts) {
            if (p instanceof ContentPart.TextPart tp && tp.text().length() >= props.minPromptChars()) {
                return true;
            }
            if (!(p instanceof ContentPart.TextPart)) {
                return true; // media parts aren't length-gated
            }
        }
        return false;
    }

    /** Only successful, non-empty completions are cached (never errors/timeouts/empties). */
    private static boolean isCacheable(ChatCompletionResponse response) {
        if (response == null || response.choices() == null || response.choices().isEmpty()) {
            return false;
        }
        var first = response.choices().get(0);
        return first.message() != null
                && first.message().content() != null
                && !first.message().content().isBlank();
    }

    private String compositeKey(ChatCompletionRequest request, String tenantId, List<ContentPart> parts) {
        List<byte[]> prints = new ArrayList<>(parts.size());
        for (ContentPart part : parts) {
            Fingerprinter fp = fingerprinters.get(part.modality());
            if (fp == null) {
                throw new IllegalStateException("no fingerprinter for modality " + part.modality());
            }
            prints.add(fp.fingerprint(part));
        }
        return CacheKeys.composite(tenantId, props.version(), modelKey(request), prints);
    }

    /** Exact model string today; {@code family} mode (collapsing variants) is a future opt-in. */
    private String modelKey(ChatCompletionRequest request) {
        return request.model();
    }

    /**
     * The L2 <em>contract scope</em>: a hash over everything that defines the shape of a correct
     * answer but is NOT the question being paraphrased — version salt, model, {@code max_tokens},
     * {@code temperature}, and the system/developer prompt. Folded into the L2 namespace so semantic
     * matching only ever collapses paraphrases produced under an identical contract. This realises
     * the two-stage "semantic recall + exact contract filter" pattern as a pre-filter partition
     * (GPTCache scoped-key / Portkey namespace style); see {@code docs/semantic-cache.md}.
     */
    private String contractScope(ChatCompletionRequest request) {
        double temperature = request.temperature() == null ? 0.0 : request.temperature();
        String maxTokens = request.maxTokens() == null ? "default" : request.maxTokens().toString();
        String contract = String.join("|",
                props.version(),
                modelKey(request),
                "max=" + maxTokens,
                "temp=" + temperature,
                "sys=" + extractor.systemText(request));
        return CacheKeys.hex(CacheKeys.sha256(contract));
    }

    // ── Per-request opt-out ─────────────────────────────────────────────────────

    /** Parsed {@code X-Cache-Control} request header. */
    public enum CacheControl {
        /** Read + write normally. */
        DEFAULT,
        /** Don't read (force recompute) but still write the fresh result. */
        NO_CACHE,
        /** Don't read and don't write (bypass the cache entirely). */
        NO_STORE;

        boolean skipRead() {
            return this == NO_CACHE || this == NO_STORE;
        }

        /** Parse the header value; unknown/blank → {@link #DEFAULT}. */
        public static CacheControl parse(String header) {
            if (header == null) {
                return DEFAULT;
            }
            return switch (header.trim().toLowerCase(Locale.ROOT)) {
                case "no-cache" -> NO_CACHE;
                case "no-store" -> NO_STORE;
                default -> DEFAULT;
            };
        }
    }
}
