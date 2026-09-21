package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.cache.content.ContentPart;
import dev.pointsman.gateway.cache.embed.ContentEmbedder;
import dev.pointsman.gateway.cache.index.VectorIndex;
import dev.pointsman.gateway.cache.store.ResponseStore;
import dev.pointsman.gateway.cache.verify.HitVerifier;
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
    /** Shipped candidates asked of the vector index per lookup ({@code pointsman.cache.l2.query-top-k}). */
    static final int QUERY_TOP_K = 10;
    private final int queryTopK;

    private final Map<Modality, ContentEmbedder> embedders = new EnumMap<>(Modality.class);
    private final VectorIndex index;
    private final ResponseStore responseStore;
    private final HitVerifier verifier;
    private final CacheThresholds thresholds;
    private final boolean refreshOnHit;
    private final CacheProperties props;

    /**
     * Absolute cap (hours) on how long refresh-on-hit may keep an entry alive past its first write —
     * bounds the staleness of a perpetually-hot entry; {@code 0} disables it. Field-injected (not a
     * constructor arg) so it is active in production but defaults to off when this class is constructed
     * directly in unit tests, preserving their refresh-on-hit assertions.
     */
    @Value("${pointsman.cache.max-age-hours:168}")
    private long maxAgeHours;

    /** Pre-derivation arity: the memo sized as if the async store queue were at its default. */
    public SemanticCache(List<ContentEmbedder> embedderBeans,
                         VectorIndex index,
                         ResponseStore responseStore,
                         HitVerifier verifier,
                         CacheThresholds thresholds,
                         boolean refreshOnHit,
                         CacheProperties props) {
        this(embedderBeans, index, responseStore, verifier, thresholds, refreshOnHit, props, 1000);
    }

    /** Pre-top-k arity: the shipped ten candidates per lookup. */
    public SemanticCache(List<ContentEmbedder> embedderBeans,
                         VectorIndex index,
                         ResponseStore responseStore,
                         HitVerifier verifier,
                         CacheThresholds thresholds,
                         boolean refreshOnHit,
                         CacheProperties props,
                         int asyncStoreQueue) {
        this(embedderBeans, index, responseStore, verifier, thresholds, refreshOnHit, props, asyncStoreQueue, QUERY_TOP_K);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public SemanticCache(List<ContentEmbedder> embedderBeans,
                         VectorIndex index,
                         ResponseStore responseStore,
                         HitVerifier verifier,
                         CacheThresholds thresholds,
                         @Value("${pointsman.cache.refresh-on-hit:true}") boolean refreshOnHit,
                         CacheProperties props,
                         @Value("${pointsman.cache.l2.async-store-queue:1000}") int asyncStoreQueue,
                         @Value("${pointsman.cache.l2.query-top-k:10}") int queryTopK) {
        if (queryTopK < 1) {
            throw new IllegalArgumentException("pointsman.cache.l2.query-top-k must be positive, was " + queryTopK);
        }
        this.queryTopK = queryTopK;
        this.queryVectorMemoCapacity = memoCapacityFor(asyncStoreQueue);
        this.recentQueryVectors = com.github.benmanes.caffeine.cache.Caffeine.newBuilder()
                .maximumSize(queryVectorMemoCapacity)
                .expireAfterWrite(Duration.ofMinutes(2))
                .build();
        for (ContentEmbedder e : embedderBeans) {
            this.embedders.putIfAbsent(e.modality(), e);
        }
        // M-DIM-GUARD: a fixed-schema index (RediSearch, DIM 384) cannot store another width;
        // per-operation failure would be a silently dead semantic tier, so a mismatch refuses
        // HERE, at boot, actionably. Embedders that have not derived a dimension yet (-1, e.g. a
        // hosted embedder whose boot probe failed) are checked by the same per-op fail-open that
        // covers every other transient - the guard fires on the knowable case.
        for (ContentEmbedder e : embedders.values()) {
            if (index.dimension() > 0 && e.dimension() > 0 && e.dimension() != index.dimension()) {
                throw new IllegalStateException("embedder '" + e.id() + "' produces "
                        + e.dimension() + "-d vectors but the vector index stores a fixed dimension of "
                        + index.dimension() + " - these spaces cannot share an index. Use the "
                        + "in-memory vector backend, or an embedder matching the index width.");
            }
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

    /**
     * Stable fingerprint of the active embedder(s) — {@code namespace:id:dimension} per modality,
     * sorted for determinism. {@link CacheService} folds this into the L2 scope so swapping or
     * upgrading an embedder auto-partitions the cache (embedding-model drift guard; audit A-10).
     */
    public String embedderFingerprint() {
        // :w{window} - the window an embedder actually reads is part of its vector space's
        // identity: the same model behind a narrower window produces FRAGMENT vectors that are
        // not comparable with full-window ones (the 128-token wrong-answer bug was exactly such
        // a comparison), so a window change repartitions the scope like a model change does.
        return embedders.values().stream()
                .map(e -> e.namespace() + ":" + e.id() + ":" + e.dimension() + ":w"
                        + (e.maxInputTokens() == Integer.MAX_VALUE ? "inf" : e.maxInputTokens()))
                .sorted()
                .collect(java.util.stream.Collectors.joining(","));
    }

    /**
     * Whether the semantic tier can serve these parts at all: every part has a present, warmed,
     * enabled embedder. Mirrors the per-part gate inside {@link #lookup}/{@link #store}, exposed
     * so {@link CacheService} can DISCLOSE "unready" distinctly from a consulted miss.
     */
    /** The cosine threshold in force for {@code m} - surfaced on every response (fix 2's
     *  always-on numbers): a suspicious hit is judged against the bar it actually faced. */
    public double activeThreshold(Modality m) {
        return thresholds.thresholdFor(m);
    }

    public boolean consultable(List<ContentPart> parts) {
        for (ContentPart part : parts) {
            ContentEmbedder e = embedders.get(part.modality());
            if (e == null || !e.ready() || !props.modalityEnabled(part.modality())) {
                return false;
            }
        }
        return true;
    }

    /**
     * THE WINDOW GUARD (fix 2 of the 128-token wrong-answer bug): whether every part fits its
     * embedder's own window. Above the window the semantic tier is SKIPPED ENTIRELY - never
     * truncated to fit, because a fragment vector matching at cosine 1.0000 is precisely how a
     * 30k-token document was served another document's answer. One implementation, consulted by
     * {@link CacheService} before BOTH the read and the write (an over-window entry must not be
     * written either - it would be a fragment a future short query could confidently match).
     * The number is the embedder's own ({@link ContentEmbedder#maxInputTokens}), never config.
     */
    public boolean fitsWindow(List<ContentPart> parts) {
        for (ContentPart part : parts) {
            ContentEmbedder e = embedders.get(part.modality());
            if (e != null && e.ready() && props.modalityEnabled(part.modality()) && !e.fits(part)) {
                return false;
            }
        }
        return true;
    }

    // ── Pair probe (admin tooling) ──────────────────────────────────────────────

    /** What {@link #probePair} computed: the cosine between the two parts and the active
     *  verifier's own judgement of the pair (query = a, stored entry = b). */
    public record PairProbe(double similarity, boolean verifierAccepts) { }

    /** The active verifier's disclosure name ({@code none} / {@code lexical} / {@code custom}). */
    public String verifierId() {
        return verifier.id();
    }

    /**
     * Answer "would {@code a} match {@code b}?" for two parts of the same modality, WITHOUT touching
     * the index or the store: embed both with the live embedder, take the dot product (embedders
     * L2-normalise, so dot == cosine), and put the pair through the ACTIVE verifier exactly as a
     * real candidate would face it — {@code b} playing the stored entry, carrying its text under
     * {@code "q"} precisely when the write path would have persisted it
     * ({@link HitVerifier#requiresQueryText}). Read-only by construction: no upsert, no KNN query,
     * no TTL refresh, no counters. The caller ({@code CacheProbeService}) has already applied the
     * min-length and window gates; this method assumes a present, ready embedder and may throw on
     * embed failure (the probe surfaces errors loudly instead of failing open — a tool answering
     * "cannot say" beats one inventing a miss).
     */
    public PairProbe probePair(ContentPart a, ContentPart b) {
        ContentEmbedder embedder = embedders.get(a.modality());
        if (embedder == null || !embedder.ready()) {
            throw new IllegalStateException("no ready embedder for modality " + a.modality());
        }
        float[] va = embedder.embed(a);
        float[] vb = embedder.embed(b);
        double dot = 0.0;
        for (int i = 0; i < Math.min(va.length, vb.length); i++) {
            dot += (double) va[i] * vb[i];
        }
        double similarity = Math.max(-1.0, Math.min(1.0, dot));
        Map<String, String> metadata = verifier.requiresQueryText()
                && b instanceof ContentPart.TextPart(String text)
                ? Map.of("q", text) : Map.of();
        boolean accepts = verifier.accept(a,
                new VectorIndex.VectorHit("_probe", similarity, metadata));
        return new PairProbe(similarity, accepts);
    }

    // ── Read ────────────────────────────────────────────────────────────────────

    /**
     * Query vectors the READ path just computed, kept briefly so the write-through of the SAME
     * miss reuses them instead of re-embedding ({@code M-VECTOR-REUSED}): the re-embed was async
     * (no request latency) but doubled embedder compute per miss and contended on the same ONNX
     * session. Content-keyed (tenant + scope + part texts), so it works regardless of which
     * thread runs the store; bounded and short-lived; an absent entry just embeds as before -
     * an optimisation, never a dependency.
     */
    // Sized ABOVE CacheService's async store queue, and DERIVED from it rather than restated:
    // the store that consumes a memo entry drains from that queue, so under a miss burst up to
    // queue-depth memos are pending at once - a memo smaller than the queue evicts entries before
    // their stores run and the burst re-embeds, which is the exact concurrent-store scenario the
    // memo exists for. The coupling used to be a comment beside a constant (1536 against a
    // default queue of 1000), so an operator raising pointsman.cache.l2.async-store-queue past
    // the memo broke the stated invariant silently. Deriving is the one of the three fixes that
    // cannot drift: the memo reads the same property the queue is built from and sits at one and
    // a half times it, the same headroom the constant carried. Worst case on overflow is still an
    // extra embed, never a wrong answer.
    private final com.github.benmanes.caffeine.cache.Cache<String, List<float[]>> recentQueryVectors;
    private final int queryVectorMemoCapacity;

    /** Content key for the vector memo; null when any part is non-text (no memoisation). */
    private static String memoKey(List<ContentPart> parts, String tenantId, String scope) {
        StringBuilder sb = new StringBuilder(tenantId).append('|').append(scope);
        for (ContentPart part : parts) {
            if (!(part instanceof ContentPart.TextPart(String text))) {
                return null;
            }
            sb.append('|').append(text);
        }
        return CacheKeys.hex(CacheKeys.sha256(sb.toString()));
    }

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
        Map<String, Long> bornById = new HashMap<>(); // id → first-write time, for the max-age cap
        Map<String, String> exactKeysById = new HashMap<>();
        Set<String> missingExactKeys = new HashSet<>();
        Modality singleModality = parts.size() == 1 ? parts.get(0).modality() : null;

        // Embed every part first, then memoise, so the write-through of this same miss can
        // reuse the vectors instead of recomputing them (see recentQueryVectors).
        float[][] vectors = new float[parts.size()][];
        for (int i = 0; i < parts.size(); i++) {
            ContentPart part = parts.get(i);
            Modality m = part.modality();
            ContentEmbedder embedder = embedders.get(m);
            if (embedder == null || !embedder.ready() || !props.modalityEnabled(m)) {
                // No embedder, embedder still warming (ContentEmbedder#ready), or modality disabled →
                // whole request MISSES. A warming semantic embedder must never be answered by lexical
                // hits (would silently break require-semantic) and must never block the request.
                return Optional.empty();
            }
            vectors[i] = embedder.embed(part);
        }
        String memo = memoKey(parts, tenantId, scope);
        if (memo != null) {
            recentQueryVectors.put(memo, List.of(vectors));
        }

        for (int i = 0; i < parts.size(); i++) {
            ContentPart part = parts.get(i);
            Modality m = part.modality();
            float[] vector = vectors[i];
            String ns = namespace(tenantId, m, scope);
            var hits = index.query(ns, vector, queryTopK, thresholds.thresholdFor(m));
            Map<String, Double> byId = new HashMap<>();
            for (var h : hits) {
                if (!verifier.accept(part, h)) {
                    continue; // cleared cosine but failed the secondary verification → drop it
                }
                byId.merge(h.id(), h.similarity(), Math::max);
                rememberBorn(bornById, h);
                String exactKey = h.metadata().get("exact_key");
                if (exactKey == null) {
                    missingExactKeys.add(h.id());
                } else {
                    // Every participating part must name the same full request. A vector or
                    // condensed-text match alone is not an exact-request match.
                    exactKeysById.merge(h.id(), exactKey, (a, b) -> a.equals(b) ? a : "");
                }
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
            // sliding TTL: a served entry stays warm — but never past its max-age (see capRefresh)
            refresh(parts, tenantId, scope, bestId, ttl, bornById.getOrDefault(bestId, 0L));
        }
        String exactKey = missingExactKeys.contains(bestId) ? null : exactKeysById.get(bestId);
        return Optional.of(CacheResult.l2(singleModality, bestScore, response)
                .withExactRequestKey(exactKey == null || exactKey.isEmpty() ? null : exactKey));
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
        store(parts, tenantId, scope, ttl, response, null);
    }

    /** Store the full exact-request fingerprint when the facade supplies one. */
    public void store(List<ContentPart> parts, String tenantId, String scope,
                      Duration ttl, ChatCompletionResponse response, String exactRequestKey) {
        String responseId = UUID.randomUUID().toString();
        boolean storedAny = false;

        // Reuse the read path's vectors for this exact content when available (see
        // recentQueryVectors) - consumed on use so the memo stays small.
        String memo = memoKey(parts, tenantId, scope);
        List<float[]> reusable = memo == null ? null : recentQueryVectors.getIfPresent(memo);
        if (reusable != null) {
            recentQueryVectors.invalidate(memo);
            if (reusable.size() != parts.size()) {
                reusable = null;
            }
        }

        for (int i = 0; i < parts.size(); i++) {
            ContentPart part = parts.get(i);
            Modality m = part.modality();
            ContentEmbedder embedder = embedders.get(m);
            if (embedder == null || !embedder.ready() || !props.modalityEnabled(m)) {
                continue; // nothing we can index for this modality yet (absent, warming, or disabled)
            }
            float[] vector = reusable != null ? reusable.get(i) : embedder.embed(part);
            Map<String, String> metadata = new HashMap<>();
            metadata.put("modality", m.token());
            metadata.put("version", props.version());
            if (exactRequestKey != null) metadata.put("exact_key", exactRequestKey);
            metadata.put("born", Long.toString(System.currentTimeMillis())); // first-write time → max-age cap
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
    private void refresh(List<ContentPart> parts, String tenantId, String scope, String id,
                         Duration ttl, long bornMillis) {
        try {
            long maxAgeMillis = maxAgeHours > 0 ? maxAgeHours * 3_600_000L : 0L;
            Duration effective = capRefresh(ttl, bornMillis, maxAgeMillis, System.currentTimeMillis());
            for (ContentPart part : parts) {
                index.refreshTtl(namespace(tenantId, part.modality(), scope), id, effective);
            }
            responseStore.refreshTtl(id, effective);
        } catch (RuntimeException e) {
            log.debug("refresh-on-hit failed (ignored; hit still served): {}", e.toString());
        }
    }

    /**
     * Cap a refresh-on-hit slide so an entry never lives past {@code born + maxAge}. Returns the base
     * {@code ttl} when the cap is off or the birth time is unknown; the time remaining until max-age
     * when that's shorter than {@code ttl}; or {@link Duration#ZERO} once max-age is reached (this hit
     * is served, then the entry expires) — bounding the staleness of a perpetually-hot entry.
     */
    static Duration capRefresh(Duration ttl, long bornMillis, long maxAgeMillis, long nowMillis) {
        if (maxAgeMillis <= 0 || bornMillis <= 0) {
            return ttl; // cap disabled, or entry predates the born marker
        }
        long remaining = bornMillis + maxAgeMillis - nowMillis;
        if (remaining <= 0) {
            return Duration.ZERO; // past max-age → don't extend; let it expire now
        }
        return Duration.ofMillis(Math.min(ttl.toMillis(), remaining));
    }

    private static void rememberBorn(Map<String, Long> bornById, VectorIndex.VectorHit hit) {
        String born = hit.metadata().get("born");
        if (born != null) {
            try {
                bornById.putIfAbsent(hit.id(), Long.parseLong(born));
            } catch (NumberFormatException ignored) {
                // malformed/absent → treated as unknown (no cap for this entry)
            }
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
     * plus a per-request <em>contract scope</em> (a hash of version salt + model + temperature +
     * system prompt + prior-context scope key + embedder fingerprint, computed by
     * {@code CacheService.contractScope}). The scope partitions the semantic space so a
     * paraphrased question only ever matches an entry produced under the <strong>identical</strong>
     * answer contract: changing the system prompt, model, or temperature lands in a different
     * namespace and is structurally a miss (the L2 false-positive guard; see
     * {@code docs/semantic-cache.md}). {@code max_tokens} is deliberately NOT part of the scope:
     * it is enforced at serve time by {@code CacheService.servableForMaxTokens} (finish-reason
     * aware), so a larger-cap request can reuse a complete short answer. A tenant flush via
     * {@code deleteByPrefix("{tenantId}:sem:")} still spans every scope.
     */
    static String namespace(String tenantId, Modality modality, String scope) {
        return tenantId + ":sem:" + modality.token() + ":" + scope;
    }

    /** One and a half times the async store queue, floored at the queue itself plus one so a
     *  queue of 1 still gets a memo larger than it: the invariant is memo >= queue, always. */
    static int memoCapacityFor(int asyncStoreQueue) {
        int queue = Math.max(asyncStoreQueue, 1);
        return Math.max(queue + 1, queue + queue / 2);
    }

    /** The memo's bound as built - derived from the queue it covers, exposed so the pin can
     *  hold the relationship rather than the number. */
    /** Candidates asked of the vector index per lookup. */
    public int queryTopK() {
        return queryTopK;
    }

    public int queryVectorMemoCapacity() {
        return queryVectorMemoCapacity;
    }
}
