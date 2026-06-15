package io.illg.gateway.cache;

import io.illg.gateway.api.dto.ChatChoice;
import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.api.dto.Usage;
import io.illg.gateway.cache.content.ContentExtractor;
import io.illg.gateway.cache.embed.ContentEmbedder;
import io.illg.gateway.cache.embed.HashingTextEmbedder;
import io.illg.gateway.cache.fingerprint.Fingerprinter;
import io.illg.gateway.cache.fingerprint.TextFingerprinter;
import io.illg.gateway.cache.index.InMemoryVectorIndex;
import io.illg.gateway.cache.index.VectorIndex;
import io.illg.gateway.cache.store.CaffeineResponseStore;
import io.illg.gateway.cache.store.ResponseStore;
import io.illg.gateway.cache.verify.AcceptingHitVerifier;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * Pure-unit tests for the cache facade — no Spring context, no Redis, no model download.
 * Each test constructs a fresh {@link CacheService} over the real components (Caffeine L1,
 * in-memory vector index, hashing embedder) so the full read/write path is exercised.
 */
class CacheServiceTest {

    private static final CacheService.CacheControl DEFAULT = CacheService.CacheControl.DEFAULT;

    /** Set by {@link #newService} so savings/metric assertions can read counters. */
    private SimpleMeterRegistry registry;

    // ── Fixtures ────────────────────────────────────────────────────────────────

    private CacheService newService(CacheProperties props, VectorIndex index) {
        ContentExtractor extractor = new ContentExtractor();
        List<Fingerprinter> fps = List.of(new TextFingerprinter());
        List<ContentEmbedder> embs = List.of(new HashingTextEmbedder());
        ExactMatchCache l1 = new ExactMatchCache(props, true);
        ResponseStore responseStore = new CaffeineResponseStore(
                10_000, Duration.ofHours(props.l2().ttlHours()));
        CacheThresholds thresholds = new CacheThresholds(new org.springframework.mock.env.MockEnvironment(), props);
        SemanticCache l2 = new SemanticCache(embs, index, responseStore, new AcceptingHitVerifier(), thresholds, true, props);
        this.registry = new SimpleMeterRegistry();
        return new CacheService(props, extractor, fps, l1, l2, registry);
    }

    private CacheService newService() {
        return newService(props(true, false), new InMemoryVectorIndex());
    }

    private static CacheProperties props(boolean enabled, boolean allowNondetSemantic) {
        return new CacheProperties(
                enabled, "exact", "v1", 20, allowNondetSemantic,
                new CacheProperties.L1(10_000, 15),
                new CacheProperties.L2(24, 0.85),
                Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, "hashing-text-v1", false)),
                Map.of());
    }

    private static ChatCompletionRequest req(String content) {
        return req(content, null);
    }

    private static ChatCompletionRequest req(String content, Double temperature) {
        return new ChatCompletionRequest(
                "gpt-4o-mini",
                List.of(new ChatMessage("user", content)),
                256, temperature, false);
    }

    private static ChatCompletionResponse resp(String content) {
        return new ChatCompletionResponse(
                "chatcmpl-1", "chat.completion", 1_700_000_000L, "gpt-4o-mini",
                List.of(new ChatChoice(0, new ChatMessage("assistant", content), "stop")),
                new Usage(10, 8, 18));
    }

    private static final String LONG_PROMPT  = "What is the capital of France?";
    private static final String PARAPHRASE_PUNCT = "What is the capital of France"; // no '?'

    // ── L1 exact ──────────────────────────────────────────────────────────────────

    @Test
    void identicalRequestHitsL1() {
        CacheService svc = newService();
        ChatCompletionRequest r = req(LONG_PROMPT);
        svc.store(r, resp("Paris."), "_anon", DEFAULT);

        CacheResult hit = svc.lookup(r, "_anon", DEFAULT);

        assertThat(hit.hit()).isTrue();
        assertThat(hit.source()).isEqualTo("HIT-L1");
        assertThat(hit.similarity()).isEqualTo(1.0);
        assertThat(hit.response().choices().get(0).message().content()).isEqualTo("Paris.");
    }

    @Test
    void unseenRequestMisses() {
        CacheService svc = newService();
        assertThat(svc.lookup(req(LONG_PROMPT), "_anon", DEFAULT).hit()).isFalse();
    }

    // ── L2 semantic ────────────────────────────────────────────────────────────────

    @Test
    void punctuationVariantHitsL2() {
        CacheService svc = newService();
        svc.store(req(LONG_PROMPT), resp("Paris."), "_anon", DEFAULT);

        // Different exact string (no '?') → L1 misses; same tokens → L2 cosine ~1.0 ≥ 0.92.
        CacheResult hit = svc.lookup(req(PARAPHRASE_PUNCT), "_anon", DEFAULT);

        assertThat(hit.hit()).isTrue();
        assertThat(hit.source()).isEqualTo("HIT-L2");
        assertThat(hit.modality()).isEqualTo(Modality.TEXT);
        assertThat(hit.similarity()).isGreaterThanOrEqualTo(0.92);
        assertThat(hit.response().choices().get(0).message().content()).isEqualTo("Paris.");
    }

    @Test
    void unrelatedPromptDoesNotHitL2() {
        CacheService svc = newService();
        svc.store(req(LONG_PROMPT), resp("Paris."), "_anon", DEFAULT);

        CacheResult miss = svc.lookup(req("Explain the rules of cricket in detail"), "_anon", DEFAULT);
        assertThat(miss.hit()).isFalse();
    }

    // ── Contract-scope partition (L2 false-positive guard) ──────────────────────────
    // The semantic space is partitioned by the "answer contract" (model + system prompt + params),
    // so a paraphrased question only matches an entry produced under the IDENTICAL contract.

    private static ChatCompletionRequest reqSys(String system, String content) {
        return new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("system", system), new ChatMessage("user", content)),
                256, null, false);
    }

    @Test
    void changedSystemPromptForcesMiss() {
        CacheService svc = newService();
        // Same question, but the system prompt asked for a short answer first…
        svc.store(reqSys("You are concise. One sentence.", LONG_PROMPT), resp("Paris."), "_anon", DEFAULT);

        // …now the caller wants an elaborate answer. Different contract → must NOT serve the short one.
        CacheResult miss = svc.lookup(reqSys("Give an exhaustive, detailed answer.", LONG_PROMPT), "_anon", DEFAULT);
        assertThat(miss.hit()).isFalse();
    }

    @Test
    void sameSystemPromptStillAllowsParaphraseHit() {
        CacheService svc = newService();
        svc.store(reqSys("You are concise.", LONG_PROMPT), resp("Paris."), "_anon", DEFAULT);

        // Identical system prompt + paraphrased question (no '?') → same scope → L2 still hits.
        CacheResult hit = svc.lookup(reqSys("You are concise.", PARAPHRASE_PUNCT), "_anon", DEFAULT);
        assertThat(hit.source()).isEqualTo("HIT-L2");
        assertThat(hit.response().choices().get(0).message().content()).isEqualTo("Paris.");
    }

    @Test
    void changedModelForcesMiss() {
        CacheService svc = newService();
        svc.store(req(LONG_PROMPT), resp("Paris."), "_anon", DEFAULT); // model gpt-4o-mini

        ChatCompletionRequest otherModel = new ChatCompletionRequest("gpt-4o",
                List.of(new ChatMessage("user", PARAPHRASE_PUNCT)), 256, null, false);
        assertThat(svc.lookup(otherModel, "_anon", DEFAULT).hit()).isFalse();
    }

    @Test
    void changedMaxTokensForcesMiss() {
        CacheService svc = newService();
        svc.store(req(LONG_PROMPT), resp("Paris."), "_anon", DEFAULT); // max_tokens 256

        ChatCompletionRequest longer = new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", PARAPHRASE_PUNCT)), 4096, null, false);
        assertThat(svc.lookup(longer, "_anon", DEFAULT).hit()).isFalse();
    }

    // ── Tenant isolation (invariant #2) ─────────────────────────────────────────────

    @Test
    void differentTenantNeverHits() {
        CacheService svc = newService();
        svc.store(req(LONG_PROMPT), resp("Paris."), "tenantA", DEFAULT);

        // Same request, different tenant → both L1 (tenant-prefixed key) and L2 (tenant namespace) miss.
        CacheResult exact      = svc.lookup(req(LONG_PROMPT), "tenantB", DEFAULT);
        CacheResult paraphrase = svc.lookup(req(PARAPHRASE_PUNCT), "tenantB", DEFAULT);

        assertThat(exact.hit()).isFalse();
        assertThat(paraphrase.hit()).isFalse();
    }

    // ── Per-request opt-out ─────────────────────────────────────────────────────────

    @Test
    void noCacheSkipsReadButStillWrites() {
        CacheService svc = newService();
        ChatCompletionRequest r = req(LONG_PROMPT);
        svc.store(r, resp("Paris."), "_anon", DEFAULT);

        // no-cache: ignore the cached entry on read...
        assertThat(svc.lookup(r, "_anon", CacheService.CacheControl.NO_CACHE).hit()).isFalse();
        // ...but a normal read still sees it.
        assertThat(svc.lookup(r, "_anon", DEFAULT).hit()).isTrue();
    }

    @Test
    void noStoreSkipsWrite() {
        CacheService svc = newService();
        ChatCompletionRequest r = req(LONG_PROMPT);

        svc.store(r, resp("Paris."), "_anon", CacheService.CacheControl.NO_STORE);

        assertThat(svc.lookup(r, "_anon", DEFAULT).hit()).isFalse();
    }

    // ── Determinism gate ────────────────────────────────────────────────────────────

    @Test
    void highTemperatureDisablesL2ButKeepsL1() {
        CacheService svc = newService();
        ChatCompletionRequest hot = req(LONG_PROMPT, 0.7);
        svc.store(hot, resp("Paris."), "_anon", DEFAULT);

        // Identical hot request still hits L1 (an exact retry should return the same sample).
        assertThat(svc.lookup(hot, "_anon", DEFAULT).source()).isEqualTo("HIT-L1");
        // A semantic variant must NOT hit L2 while temperature > 0.
        assertThat(svc.lookup(req(PARAPHRASE_PUNCT, 0.7), "_anon", DEFAULT).hit()).isFalse();
    }

    @Test
    void highTemperatureSemanticAllowedWhenConfigured() {
        CacheService svc = newService(props(true, true), new InMemoryVectorIndex());
        svc.store(req(LONG_PROMPT, 0.7), resp("Paris."), "_anon", DEFAULT);

        CacheResult hit = svc.lookup(req(PARAPHRASE_PUNCT, 0.7), "_anon", DEFAULT);
        assertThat(hit.source()).isEqualTo("HIT-L2");
    }

    // ── Min-length guard ────────────────────────────────────────────────────────────

    @Test
    void shortPromptSkipsL2ButUsesL1() {
        CacheService svc = newService();
        ChatCompletionRequest shortReq = req("hi there");          // "user: hi there" < 20 chars
        svc.store(shortReq, resp("hello"), "_anon", DEFAULT);

        assertThat(svc.lookup(shortReq, "_anon", DEFAULT).source()).isEqualTo("HIT-L1");
        assertThat(svc.lookup(req("hi there!"), "_anon", DEFAULT).hit()).isFalse(); // L1 miss, L2 skipped
    }

    // ── Non-cacheable responses ─────────────────────────────────────────────────────

    @Test
    void emptyChoicesResponseNotCached() {
        CacheService svc = newService();
        ChatCompletionRequest r = req(LONG_PROMPT);
        ChatCompletionResponse empty = new ChatCompletionResponse(
                "id", "chat.completion", 1L, "gpt-4o-mini", List.of(), null);

        svc.store(r, empty, "_anon", DEFAULT);

        assertThat(svc.lookup(r, "_anon", DEFAULT).hit()).isFalse();
    }

    @Test
    void blankContentResponseNotCached() {
        CacheService svc = newService();
        ChatCompletionRequest r = req(LONG_PROMPT);
        svc.store(r, resp("   "), "_anon", DEFAULT);
        assertThat(svc.lookup(r, "_anon", DEFAULT).hit()).isFalse();
    }

    // ── Disabled cache ──────────────────────────────────────────────────────────────

    @Test
    void disabledCacheAlwaysMisses() {
        CacheService svc = newService(props(false, false), new InMemoryVectorIndex());
        ChatCompletionRequest r = req(LONG_PROMPT);
        svc.store(r, resp("Paris."), "_anon", DEFAULT);
        assertThat(svc.lookup(r, "_anon", DEFAULT).hit()).isFalse();
    }

    // ── Fail open ───────────────────────────────────────────────────────────────────

    // ── Invalidation & tokens-saved metric ─────────────────────────────────────────

    @Test
    void invalidateAllClearsBothLayers() {
        CacheService svc = newService();
        svc.store(req(LONG_PROMPT), resp("Paris."), "_anon", DEFAULT);
        assertThat(svc.lookup(req(LONG_PROMPT), "_anon", DEFAULT).hit()).isTrue();

        svc.invalidateAll();

        assertThat(svc.lookup(req(LONG_PROMPT), "_anon", DEFAULT).hit()).isFalse();      // L1 flushed
        assertThat(svc.lookup(req(PARAPHRASE_PUNCT), "_anon", DEFAULT).hit()).isFalse(); // L2 flushed
    }

    @Test
    void invalidateTenantClearsThatTenant() {
        CacheService svc = newService();
        svc.store(req(LONG_PROMPT), resp("Paris."), "tenantA", DEFAULT);

        svc.invalidateTenant("tenantA");

        assertThat(svc.lookup(req(LONG_PROMPT), "tenantA", DEFAULT).hit()).isFalse();
        assertThat(svc.lookup(req(PARAPHRASE_PUNCT), "tenantA", DEFAULT).hit()).isFalse();
    }

    @Test
    void cacheHitRecordsTokensSaved() {
        CacheService svc = newService();
        svc.store(req(LONG_PROMPT), resp("Paris."), "_anon", DEFAULT); // usage = (prompt 10, completion 8)
        assertThat(svc.lookup(req(LONG_PROMPT), "_anon", DEFAULT).source()).isEqualTo("HIT-L1");

        assertThat(registry.counter("gateway.cache.tokens_saved", "kind", "completion").count()).isEqualTo(8.0);
        assertThat(registry.counter("gateway.cache.tokens_saved", "kind", "prompt").count()).isEqualTo(10.0);
        assertThat(registry.counter("gateway.cache.requests_saved").count()).isEqualTo(1.0);
    }

    @Test
    void indexFailureFailsOpen() {
        VectorIndex throwing = new VectorIndex() {
            @Override public void upsert(String ns, String id, float[] v, Map<String, String> md, Duration ttl) {
                throw new RuntimeException("boom-upsert");
            }
            @Override public List<VectorHit> query(String ns, float[] v, int topK, double threshold) {
                throw new RuntimeException("boom-query");
            }
            @Override public void deleteByPrefix(String prefix) { }
        };
        CacheService svc = newService(props(true, false), throwing);
        ChatCompletionRequest r = req(LONG_PROMPT);

        // store must not propagate the upsert failure (L1 still works)...
        assertThatCode(() -> svc.store(r, resp("Paris."), "_anon", DEFAULT)).doesNotThrowAnyException();
        // L1 was still written despite L2 failing.
        assertThat(svc.lookup(r, "_anon", DEFAULT).source()).isEqualTo("HIT-L1");
        // ...and a lookup that reaches the failing L2 path returns a miss, not an exception.
        assertThat(svc.lookup(req(PARAPHRASE_PUNCT), "_anon", DEFAULT).hit()).isFalse();
    }
}
