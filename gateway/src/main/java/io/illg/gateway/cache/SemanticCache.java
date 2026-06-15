package io.illg.gateway.cache;

import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.cache.content.ContentPart;
import io.illg.gateway.cache.embed.ContentEmbedder;
import io.illg.gateway.cache.index.VectorIndex;
import io.illg.gateway.cache.store.ResponseStore;
import io.illg.gateway.cache.verify.HitVerifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * L2 semantic cache: per-modality vector namespaces over a {@link VectorIndex}, plus a
 * response store keyed by a shared response id.
 *
 * <h2>Matching</h2>
 * <ul>
 *   <li><strong>Single part (v0.1 text):</strong> embed the part, KNN query its
 *       {@code {tenant}:sem:{modality}} namespace, take the top hit ≥ threshold.</li>
 *   <li><strong>Multi part (gate mode, v0.2 mixed-modality):</strong> every part must produce a
 *       hit, and the hits must agree on a common response id; the match similarity is the
 *       <em>minimum</em> across parts (the weakest link). Never serve a response whose image (or
 *       any) part wasn't matched — {@code docs/semantic-cache.md} E17.</li>
 * </ul>
 *
 * <h2>Storage</h2>
 * <p>On write a single {@code responseId} is generated; each part's vector is upserted under that
 * id in its modality namespace, and the response is stored once under {@code responseId}. An L2
 * hit whose response has since expired degrades to a miss.
 *
 * <p>All methods may throw; the orchestrating {@link CacheService} treats any throw as a miss /
 * no-op (fail open).
 */
@Component
public class SemanticCache {

    private static final Logger log = LoggerFactory.getLogger(SemanticCache.class);
    private static final int QUERY_TOP_K = 10;

    private final Map<Modality, ContentEmbedder> embedders = new EnumMap<>(Modality.class);
    private final VectorIndex index;
    private final ResponseStore responseStore;
    private final HitVerifier verifier;
    private final CacheThresholds thresholds;
    private final boolean refreshOnHit;
    private final CacheProperties props;

    public SemanticCache(List<ContentEmbedder> embedderBeans,
                         VectorIndex index,
                         ResponseStore responseStore,
                         HitVerifier verifier,
                         CacheThresholds thresholds,
                         @Value("${illg.cache.refresh-on-hit:true}") boolean refreshOnHit,
                         CacheProperties props) {
        for (ContentEmbedder e : embedderBeans) {
            this.embedders.putIfAbsent(e.modality(), e);
        }
        this.index = index;
        this.responseStore = responseStore;
        this.verifier = verifier;
        this.thresholds = thresholds;
        this.refreshOnHit = refreshOnHit;
        this.props = props;
        log.info("SemanticCache initialised with embedders={} index={} responseStore={} verifier={} refreshOnHit={}",
                embedders.keySet(), index.getClass().getSimpleName(),
                responseStore.getClass().getSimpleName(), verifier.getClass().getSimpleName(), refreshOnHit);
    }

    // ── Read ────────────────────────────────────────────────────────────────────

    /** Look up using the global L2 TTL for refresh-on-hit. */
    public Optional<CacheResult> lookup(List<ContentPart> parts, String tenantId, String scope) {
        return lookup(parts, tenantId, scope, defaultTtl());
    }

    /**
     * @param ttl the (possibly per-model) lifetime used to slide the entry on a refresh-on-hit.
     * @return an L2 hit, or {@link Optional#empty()} on miss. Caller (CacheService) has already
     *         applied the determinism gate and min-length guard.
     */
    public Optional<CacheResult> lookup(List<ContentPart> parts, String tenantId, String scope, Duration ttl) {
        // Per-part candidate maps: id → similarity (only parts with an enabled embedder count).
        List<Map<String, Double>> perPart = new ArrayList<>(parts.size());
        Modality singleModality = parts.size() == 1 ? parts.get(0).modality() : null;

        for (ContentPart part : parts) {
            Modality m = part.modality();
            ContentEmbedder embedder = embedders.get(m);
            if (embedder == null || !props.modalityEnabled(m)) {
                return Optional.empty(); // can't match this part → whole request misses (gate)
            }
            float[] vector = embedder.embed(part);
            String ns = namespace(tenantId, m, scope);
            var hits = index.query(ns, vector, QUERY_TOP_K, thresholds.thresholdFor(m));
            Map<String, Double> byId = new HashMap<>();
            for (var h : hits) {
                if (!verifier.accept(part, h)) {
                    continue; // cleared cosine but failed the secondary verification → drop it
                }
                byId.merge(h.id(), h.similarity(), Math::max);
            }
            if (byId.isEmpty()) {
                return Optional.empty(); // nothing survived threshold + verification for this part
            }
            perPart.add(byId);
        }

        // Intersect candidate ids across all parts (gate). Single-part → trivially the part's ids.
        Set<String> common = new HashSet<>(perPart.get(0).keySet());
        for (int i = 1; i < perPart.size(); i++) {
            common.retainAll(perPart.get(i).keySet());
        }
        if (common.isEmpty()) {
            return Optional.empty();
        }

        // Pick the id maximising the weakest-link similarity across parts.
        String bestId = null;
        double bestScore = -1.0;
        for (String id : common) {
            double minSim = 1.0;
            for (Map<String, Double> byId : perPart) {
                minSim = Math.min(minSim, byId.get(id));
            }
            if (minSim > bestScore) {
                bestScore = minSim;
                bestId = id;
            }
        }

        ChatCompletionResponse response = responseStore.get(bestId).orElse(null);
        if (response == null) {
            return Optional.empty(); // vector outlived its response → miss
        }
        if (refreshOnHit) {
            refresh(parts, tenantId, scope, bestId, ttl); // sliding TTL: a served entry stays warm
        }
        return Optional.of(CacheResult.l2(singleModality, bestScore, response));
    }

    // ── Write ─────────────────────────────────────────────────────────────────────

    /** Store using the global L2 TTL. */
    public void store(List<ContentPart> parts, String tenantId, String scope,
                      ChatCompletionResponse response) {
        store(parts, tenantId, scope, defaultTtl(), response);
    }

    /**
     * Store the response under one shared id, with one vector per part in its modality namespace.
     *
     * @param ttl the (possibly per-model) entry lifetime — see {@link CacheProperties#l2TtlFor}.
     */
    public void store(List<ContentPart> parts, String tenantId, String scope,
                      Duration ttl, ChatCompletionResponse response) {
        String responseId = UUID.randomUUID().toString();
        boolean storedAny = false;

        for (ContentPart part : parts) {
            Modality m = part.modality();
            ContentEmbedder embedder = embedders.get(m);
            if (embedder == null || !props.modalityEnabled(m)) {
                continue; // nothing we can index for this modality yet
            }
            float[] vector = embedder.embed(part);
            Map<String, String> metadata = new HashMap<>();
            metadata.put("modality", m.token());
            metadata.put("version", props.version());
            // Persist the query text only when a verifier needs it — keeps prompts out of the
            // index unless verification is explicitly enabled.
            if (verifier.requiresQueryText() && part instanceof ContentPart.TextPart(String text)) {
                metadata.put("q", text);
            }
            index.upsert(namespace(tenantId, m, scope), responseId, vector, metadata, ttl);
            storedAny = true;
        }

        if (storedAny) {
            responseStore.put(responseId, response, ttl);
        }
    }

    /**
     * Slide the TTL of the matched vector(s) and the response body so a frequently-served entry
     * stays warm (refresh on hit). Swallows failures: a refresh hiccup must never turn a valid hit
     * into a miss.
     */
    private void refresh(List<ContentPart> parts, String tenantId, String scope, String id, Duration ttl) {
        try {
            for (ContentPart part : parts) {
                index.refreshTtl(namespace(tenantId, part.modality(), scope), id, ttl);
            }
            responseStore.refreshTtl(id, ttl);
        } catch (RuntimeException e) {
            log.debug("refresh-on-hit failed (ignored; hit still served): {}", e.toString());
        }
    }

    private Duration defaultTtl() {
        return Duration.ofHours(props.l2().ttlHours());
    }

    // ── Invalidation ────────────────────────────────────────────────────────────────

    /** Flush all L2 entries (vectors + response bodies) across every tenant and scope. */
    public void invalidateAll() {
        index.deleteByPrefix("");   // empty prefix matches every namespace
        responseStore.clear();
    }

    /**
     * Flush a tenant's L2 semantic entries (every modality + scope) via the namespace prefix.
     * Orphaned response bodies — keyed by id, not tenant — age out by TTL.
     */
    public void invalidateTenant(String tenantId) {
        index.deleteByPrefix(tenantId + ":sem:");
    }

    /**
     * {@code "{tenantId}:sem:{modality}:{scope}"} — tenant- and modality-scoped (invariant #2),
     * plus a per-request <em>contract scope</em> (a hash of model + system prompt + generation
     * params, computed in {@code CacheService}). The scope partitions the semantic space so a
     * paraphrased question only ever matches an entry produced under the <strong>identical</strong>
     * answer contract: changing the system prompt, model, or {@code max_tokens} lands in a different
     * namespace and is structurally a miss (the L2 false-positive guard; see
     * {@code docs/semantic-cache.md}). A tenant flush via {@code deleteByPrefix("{tenantId}:sem:")}
     * still spans every scope.
     */
    static String namespace(String tenantId, Modality modality, String scope) {
        return tenantId + ":sem:" + modality.token() + ":" + scope;
    }
}
