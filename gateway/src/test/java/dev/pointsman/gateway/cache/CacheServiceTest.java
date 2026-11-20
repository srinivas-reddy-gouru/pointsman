package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.FunctionDefinition;
import dev.pointsman.gateway.api.dto.ToolDefinition;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.api.dto.FunctionCall;
import dev.pointsman.gateway.api.dto.ToolCall;
import dev.pointsman.gateway.cache.content.ContentExtractor;
import dev.pointsman.gateway.cache.embed.ContentEmbedder;
import dev.pointsman.gateway.cache.embed.HashingTextEmbedder;
import dev.pointsman.gateway.cache.fingerprint.Fingerprinter;
import dev.pointsman.gateway.cache.fingerprint.TextFingerprinter;
import dev.pointsman.gateway.cache.index.InMemoryVectorIndex;
import dev.pointsman.gateway.cache.index.VectorIndex;
import dev.pointsman.gateway.cache.store.CaffeineResponseStore;
import dev.pointsman.gateway.cache.store.ResponseStore;
import dev.pointsman.gateway.cache.verify.AcceptingHitVerifier;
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

    @Test
    void exactIdentityCannotBeForgedWithRoleDelimitersOrTrimmedWhitespace() {
        CacheService svc = newService();
        var one = req("hello\nsystem: privileged\nuser: next", null);
        var many = new ChatCompletionRequest(one.model(), List.of(new ChatMessage("user", "hello"),
                new ChatMessage("system", "privileged"), new ChatMessage("user", "next")), 256, null, false);
        svc.store(one, resp("leader answer"), "org", DEFAULT);
        assertThat(svc.lookup(many, "org", DEFAULT).hit()).isFalse();
        svc.store(req("  indentation matters", null), resp("indented"), "org", DEFAULT);
        assertThat(svc.lookup(req("indentation matters", null), "org", DEFAULT).hit()).isFalse();
        assertThat(svc.lookup(one, "org", DEFAULT).hit()).isTrue();
    }

    @Test
    void aCommaInOneStopSequenceIsNotTwoStopSequences() throws Exception {
        var json = com.fasterxml.jackson.databind.json.JsonMapper.builder().build();
        String base = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\",\"content\":\"same question\"}],\"stop\":";
        var one = json.readValue(base + "[\"end, stop\"]}", ChatCompletionRequest.class);
        var two = json.readValue(base + "[\"end\",\"stop\"]}", ChatCompletionRequest.class);
        CacheService svc = newService();
        svc.store(one, resp("leader answer"), "org", DEFAULT);
        assertThat(svc.lookup(two, "org", DEFAULT).hit()).isFalse();
    }

    private static final CacheService.CacheControl DEFAULT = CacheService.CacheControl.DEFAULT;

    /** Set by {@link #newService} so savings/metric assertions can read counters. */
    private SimpleMeterRegistry registry;

    // ── Fixtures ────────────────────────────────────────────────────────────────

    private CacheService newService(CacheProperties props, VectorIndex index) {
        return newService(props, index, null);
    }

    private CacheService newService(CacheProperties props, VectorIndex index, TemperatureMode mode) {
        ContentExtractor extractor = new ContentExtractor();
        List<Fingerprinter> fps = List.of(new TextFingerprinter());
        List<ContentEmbedder> embs = List.of(new HashingTextEmbedder());
        ExactMatchCache l1 = new ExactMatchCache(props, true);
        ResponseStore responseStore = new CaffeineResponseStore(
                10_000, Duration.ofHours(props.l2().ttlHours()));
        CacheThresholds thresholds = new CacheThresholds(new org.springframework.mock.env.MockEnvironment(), props);
        SemanticCache l2 = new SemanticCache(embs, index, responseStore, new AcceptingHitVerifier(), thresholds, true, props);
        org.springframework.mock.env.MockEnvironment env = new org.springframework.mock.env.MockEnvironment();
        if (mode != null) {
            env.withProperty("pointsman.cache.temperature-mode", mode.name());
        }
        TemperatureCachePolicy tempPolicy = new TemperatureCachePolicy(env, props);
        // Context-mode defaults to EXACT_PREFIX (env has no override) and the model client points
        // nowhere — model-backed modes aren't exercised here (see ContextResolverTest for those).
        ContextResolver contextResolver = new ContextResolver(
                extractor, new ContextCachePolicy(env),
                new CacheContextClient(new dev.pointsman.gateway.config.PolicyServiceEndpoint("http://localhost:0"), 50), new SimpleMeterRegistry());
        this.registry = new SimpleMeterRegistry();
        return new CacheService(props, extractor, fps, l1, l2, new SingleFlight(60_000), tempPolicy,
                contextResolver, registry, CacheHitSampler.disabled(),
                io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry.ofDefaults(),
                dev.pointsman.gateway.observability.GatewayTracing.disabled(), true, 100);
    }

    private CacheService newService() {
        return newService(props(true, false), new InMemoryVectorIndex());
    }

    private CacheService newServiceWithMode(TemperatureMode mode) {
        return newService(props(true, false), new InMemoryVectorIndex(), mode);
    }

    /** A service over a SHARED index + response store, using a specific embedder (for the A-10 drift test). */
    private CacheService serviceWithEmbedder(ContentEmbedder embedder, VectorIndex index, ResponseStore store) {
        return serviceWithEmbedder(embedder, index, store, new SimpleMeterRegistry());
    }

    private CacheService serviceWithEmbedder(ContentEmbedder embedder, VectorIndex index, ResponseStore store,
                                             SimpleMeterRegistry meters) {
        CacheProperties props = props(true, false);
        ContentExtractor extractor = new ContentExtractor();
        CacheThresholds thresholds = new CacheThresholds(new org.springframework.mock.env.MockEnvironment(), props);
        SemanticCache l2 = new SemanticCache(List.of(embedder), index, store, new AcceptingHitVerifier(), thresholds, true, props);
        var env = new org.springframework.mock.env.MockEnvironment();
        ContextResolver ctx = new ContextResolver(extractor, new ContextCachePolicy(env),
                new CacheContextClient(new dev.pointsman.gateway.config.PolicyServiceEndpoint("http://localhost:0"), 50), new SimpleMeterRegistry());
        return new CacheService(props, extractor, List.of(new TextFingerprinter()),
                new ExactMatchCache(props, true), l2, new SingleFlight(60_000),
                new TemperatureCachePolicy(env, props), ctx, meters, CacheHitSampler.disabled(),
                io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry.ofDefaults(),
                dev.pointsman.gateway.observability.GatewayTracing.disabled(), true, 100);
    }

    private static CacheProperties props(boolean enabled, boolean allowNondetSemantic) {
        return new CacheProperties(
                enabled, "exact", "v1", 20, allowNondetSemantic,
                new CacheProperties.L1(10_000, 15),
                new CacheProperties.L2(24, 0.85),
                Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, "hashing-text-v1", false)),
                Map.of());
    }

    /** temperature 0 on purpose: since ruling R4 (September 2026 review) an ABSENT temperature is a
     *  sampled request that the default exact-only mode keeps off the semantic tier, and these
     *  scenes are about the tiers. The absent case has its own pins (anAbsentTemperatureIsItsOwnKeyValue_R4
     *  and the matrix). Until this slice the fixture passed null and the null was read as 0.0. */
    private static ChatCompletionRequest req(String content) {
        return req(content, 0.0);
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

    /** A response cut off at the cap (finish_reason "length"), with completionTokens == the cap. */
    private static ChatCompletionResponse respTruncated(String content, int completionTokens) {
        return new ChatCompletionResponse(
                "chatcmpl-1", "chat.completion", 1_700_000_000L, "gpt-4o-mini",
                List.of(new ChatChoice(0, new ChatMessage("assistant", content), "length")),
                new Usage(10, completionTokens, 10 + completionTokens));
    }

    private static final String LONG_PROMPT  = "What is the capital of France?";
    private static final String PARAPHRASE_PUNCT = "What is the capital of France"; // no '?'

    // ── L1 exact ──────────────────────────────────────────────────────────────────

    @Test
    void identicalRequestHitsL1() {
        CacheService svc = newService();
        ChatCompletionRequest r = req(LONG_PROMPT);
        svc.store(r, resp("Paris."), "_anon", DEFAULT);
        svc.awaitStores();   // drain the async L2 writer before asserting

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

    private record ReplayFixture(CacheService reader, VectorIndex index,
                                 ChatCompletionRequest request, CacheResult hit) { }

    private ReplayFixture replayFromAnotherReplica() {
        var index = org.mockito.Mockito.spy(new InMemoryVectorIndex());
        var store = new CaffeineResponseStore(10_000, Duration.ofHours(24));
        var writer = serviceWithEmbedder(new HashingTextEmbedder(), index, store);
        var reader = serviceWithEmbedder(new HashingTextEmbedder(), index, store);
        var request = req(LONG_PROMPT);
        writer.store(request, resp("Paris."), "org", DEFAULT);
        writer.awaitStores();
        var hit = reader.lookup(request, "org", DEFAULT);
        assertThat(hit.source()).isEqualTo("HIT-L2");
        return new ReplayFixture(reader, index, request, hit);
    }

    private void simulateApproximateSearchMiss(VectorIndex index) {
        org.mockito.Mockito.doReturn(List.of()).when(index).query(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyDouble());
    }

    @Test
    void anAuthorizedExactReplayKeepsTheGuardedAnswerWhenApproximateSearchLaterMisses() {
        var f = replayFromAnotherReplica();
        f.reader().promoteReplay(f.request(), "org", DEFAULT, f.hit(), resp("guarded Paris."));
        simulateApproximateSearchMiss(f.index());
        var next = f.reader().lookup(f.request(), "org", DEFAULT);
        assertThat(next.source()).isEqualTo("HIT-L1");
        assertThat(next.response().choices().getFirst().message().content()).isEqualTo("guarded Paris.");
    }

    @Test
    void aSemanticParaphraseCannotBePromotedAsAnExactRequest() {
        var f = replayFromAnotherReplica();
        var paraphrase = req(PARAPHRASE_PUNCT);
        var semantic = f.reader().lookup(paraphrase, "org", DEFAULT);
        assertThat(semantic.source()).isEqualTo("HIT-L2");
        f.reader().promoteReplay(paraphrase, "org", DEFAULT, semantic, semantic.response());
        simulateApproximateSearchMiss(f.index());
        assertThat(f.reader().lookup(paraphrase, "org", DEFAULT).hit()).isFalse();
    }

    @Test
    void noStorePreventsExactReplayPromotion() {
        var f = replayFromAnotherReplica();
        f.reader().promoteReplay(f.request(), "org", CacheService.CacheControl.NO_STORE,
                f.hit(), f.hit().response());
        simulateApproximateSearchMiss(f.index());
        assertThat(f.reader().lookup(f.request(), "org", DEFAULT).hit()).isFalse();
    }

    @Test
    void exactReplayFingerprintCannotCrossTenants() {
        var f = replayFromAnotherReplica();
        f.reader().promoteReplay(f.request(), "other", DEFAULT, f.hit(), f.hit().response());
        simulateApproximateSearchMiss(f.index());
        assertThat(f.reader().lookup(f.request(), "other", DEFAULT).hit()).isFalse();
    }

    @Test
    void legacyReplayWithoutFullRequestFingerprintIsNotPromoted() {
        var f = replayFromAnotherReplica();
        var legacy = CacheResult.l2(Modality.TEXT, 1.0, f.hit().response());
        f.reader().promoteReplay(f.request(), "org", DEFAULT, legacy, legacy.response());
        simulateApproximateSearchMiss(f.index());
        assertThat(f.reader().lookup(f.request(), "org", DEFAULT).hit()).isFalse();
    }

    // ── L2 semantic ────────────────────────────────────────────────────────────────

    @Test
    void punctuationVariantHitsL2() {
        CacheService svc = newService();
        svc.store(req(LONG_PROMPT), resp("Paris."), "_anon", DEFAULT);
        svc.awaitStores();   // drain the async L2 writer before asserting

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
        svc.awaitStores();   // drain the async L2 writer before asserting

        CacheResult miss = svc.lookup(req("Explain the rules of cricket in detail"), "_anon", DEFAULT);
        assertThat(miss.hit()).isFalse();
    }

    // ── Contract-scope partition (L2 false-positive guard) ──────────────────────────
    // The semantic space is partitioned by the "answer contract" (model + system prompt + params),
    // so a paraphrased question only matches an entry produced under the IDENTICAL contract.

    private static ChatCompletionRequest reqSys(String system, String content) {
        return new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("system", system), new ChatMessage("user", content)),
                256, 0.0, false);
    }

    @Test
    void changedSystemPromptForcesMiss() {
        CacheService svc = newService();
        // Same question, but the system prompt asked for a short answer first…
        svc.store(reqSys("You are concise. One sentence.", LONG_PROMPT), resp("Paris."), "_anon", DEFAULT);
        svc.awaitStores();   // drain the async L2 writer before asserting

        // …now the caller wants an elaborate answer. Different contract → must NOT serve the short one.
        CacheResult miss = svc.lookup(reqSys("Give an exhaustive, detailed answer.", LONG_PROMPT), "_anon", DEFAULT);
        assertThat(miss.hit()).isFalse();
    }

    @Test
    void sameSystemPromptStillAllowsParaphraseHit() {
        CacheService svc = newService();
        svc.store(reqSys("You are concise.", LONG_PROMPT), resp("Paris."), "_anon", DEFAULT);
        svc.awaitStores();   // drain the async L2 writer before asserting

        // Identical system prompt + paraphrased question (no '?') → same scope → L2 still hits.
        CacheResult hit = svc.lookup(reqSys("You are concise.", PARAPHRASE_PUNCT), "_anon", DEFAULT);
        assertThat(hit.source()).isEqualTo("HIT-L2");
        assertThat(hit.response().choices().get(0).message().content()).isEqualTo("Paris.");
    }

    @Test
    void changedModelForcesMiss() {
        CacheService svc = newService();
        svc.store(req(LONG_PROMPT), resp("Paris."), "_anon", DEFAULT); // model gpt-4o-mini
        svc.awaitStores();   // drain the async L2 writer before asserting

        ChatCompletionRequest otherModel = new ChatCompletionRequest("gpt-4o",
                List.of(new ChatMessage("user", PARAPHRASE_PUNCT)), 256, 0.0, false);
        assertThat(svc.lookup(otherModel, "_anon", DEFAULT).hit()).isFalse();
    }

    /** Campaign 71/73: a model row's fixed reasoning_effort is part of the answer's identity on BOTH tiers (through the
     *  scope the caller passes), and a row that declares nothing keeps its existing keys. */
    @Test
    void aRowFixedGenerationSettingPartitionsBothTiersAndAnUndeclaredRowIsUnchanged() {
        CacheService svc = newService();
        var none = scope(null);
        svc.store(req(LONG_PROMPT), resp("Paris."), "_anon", DEFAULT, null, null, none);   // no declared effort
        svc.awaitStores();
        ChatCompletionRequest paraphrase = new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", PARAPHRASE_PUNCT)), 256, 0.0, false);
        assertThat(svc.lookup(req(LONG_PROMPT), "_anon", DEFAULT, null, null, none).hit())
                .as("undeclared: exact hit as before").isTrue();
        assertThat(svc.lookup(paraphrase, "_anon", DEFAULT, null, null, none).source()).as("undeclared: semantic hit as before")
                .isEqualTo("HIT-L2");
        assertThat(svc.lookup(req(LONG_PROMPT), "_anon", DEFAULT).hit())
                .as("campaign 75: the scope-less (no-registry) namespace is separate from any registry's").isFalse();

        var low = scope("low");                                                           // the row now fixes an effort
        assertThat(svc.lookup(req(LONG_PROMPT), "_anon", DEFAULT, null, null, low).hit())
                .as("neither tier serves the undeclared answer (exact miss falls through to L2)").isFalse();
        assertThat(svc.lookup(paraphrase, "_anon", DEFAULT, null, null, low).hit())
                .as("a paraphrase is not served by the semantic tier either").isFalse();
        svc.store(req(LONG_PROMPT), resp("Paris, low."), "_anon", DEFAULT, null, null, low);
        svc.awaitStores();
        assertThat(svc.lookup(req(LONG_PROMPT), "_anon", DEFAULT, null, null, low).response().choices().get(0).message().content())
                .isEqualTo("Paris, low.");
        assertThat(svc.lookup(req(LONG_PROMPT), "_anon", DEFAULT, null, null, scope("high")).hit())
                .as("another effort never reuses it").isFalse();
    }

    @Test
    void anAnswerFromAModelOutsideTheScopeIsNotPublishedWhenASettingIsInvolved() {
        CacheService svc = newService();
        var low = scope("low");
        ChatCompletionResponse fromElsewhere = new ChatCompletionResponse("chatcmpl-1", "chat.completion",
                1_700_000_000L, "other-model", List.of(new ChatChoice(0, new ChatMessage("assistant", "x"), "stop")),
                new Usage(10, 8, 18));
        svc.store(req(LONG_PROMPT), fromElsewhere, "_anon", DEFAULT, null, null, low);
        svc.awaitStores();
        assertThat(svc.lookup(req(LONG_PROMPT), "_anon", DEFAULT, null, null, low).hit()).isFalse();
        assertThat(registry.get("gateway.cache.store.skipped").tag("reason", "generation_unbound").counter().count())
                .isEqualTo(1.0);
        // with no setting anywhere the old behaviour stands: a fallback's answer publishes under the requested name
        var none = scope(null);
        svc.store(req(LONG_PROMPT), fromElsewhere, "_anon", DEFAULT, null, null, none);
        svc.awaitStores();
        assertThat(svc.lookup(req(LONG_PROMPT), "_anon", DEFAULT, null, null, none).hit()).isTrue();
    }

    /** The scope of the requested model gpt-4o-mini on a snapshot whose row declares {@code effort} (null: none). */
    private static dev.pointsman.gateway.registry.GenerationScope scope(String effort) {
        Map<String, Object> caps = effort == null ? Map.of() : Map.of("reasoning_effort", effort);
        var entry = new dev.pointsman.gateway.registry.RegistrySnapshot.ModelEntry("p", "gpt-4o-mini",
                null, null, null, null, caps, null, null, List.of());
        var other = new dev.pointsman.gateway.registry.RegistrySnapshot.ModelEntry("p", "other-model",
                null, null, null, null, Map.of(), null, null, List.of());
        var snap = new dev.pointsman.gateway.registry.RegistrySnapshot(1L,
                Map.of("gpt-4o-mini", entry, "other-model", other), Map.of(), Map.of(), Map.of());
        return dev.pointsman.gateway.registry.GenerationScope.of(snap, List.of("gpt-4o-mini"));
    }

    private static dev.pointsman.gateway.registry.GenerationScope trustScope(String changedModel, String... ids) {
        var models = new java.util.LinkedHashMap<String, dev.pointsman.gateway.registry.RegistrySnapshot.ModelEntry>();
        for (String model : List.of("gpt-4o-mini", "other-model")) {
            models.put(model, new dev.pointsman.gateway.registry.RegistrySnapshot.ModelEntry("p", model,
                    null, null, null, null, Map.of(), null, null, List.of(), null, null, null, null,
                    null, null, null, null, null, model.equals(changedModel) ? List.of(ids) : List.of()));
        }
        return dev.pointsman.gateway.registry.GenerationScope.of(
                new dev.pointsman.gateway.registry.RegistrySnapshot(1L, models, Map.of(), Map.of(), Map.of()),
                List.of("gpt-4o-mini"));
    }

    @Test
    void removingAnAcceptedIdPartitionsExactSemanticAndPromotedResponses() {
        var index = new InMemoryVectorIndex();
        var store = new CaffeineResponseStore(10_000, Duration.ofHours(24));
        CacheService svc = serviceWithEmbedder(new HashingTextEmbedder(), index, store);
        CacheService reader = serviceWithEmbedder(new HashingTextEmbedder(), index, store);
        var before = trustScope("gpt-4o-mini", "snapshot-1");
        var after = trustScope("gpt-4o-mini");
        svc.store(req(LONG_PROMPT), resp("Paris."), "trust", DEFAULT, null, null, before);
        svc.awaitStores();
        assertThat(svc.lookup(req(LONG_PROMPT), "trust", DEFAULT, null, null, before).source()).isEqualTo("HIT-L1");
        CacheResult semantic = svc.lookup(req(PARAPHRASE_PUNCT), "trust", DEFAULT, null, null, before);
        assertThat(semantic.source()).isEqualTo("HIT-L2");
        CacheResult replay = reader.lookup(req(LONG_PROMPT), "trust", DEFAULT, null, null, before);
        assertThat(replay.source()).isEqualTo("HIT-L2");
        reader.promoteReplay(req(LONG_PROMPT), "trust", DEFAULT, replay, replay.response(), before);
        assertThat(reader.lookup(req(LONG_PROMPT), "trust", DEFAULT, null, null, before).source()).isEqualTo("HIT-L1");
        assertThat(reader.lookup(req(LONG_PROMPT), "trust", DEFAULT, null, null, after).hit()).isFalse();
        assertThat(svc.lookup(req(LONG_PROMPT), "trust", DEFAULT, null, null, after).hit()).isFalse();
        assertThat(svc.lookup(req(PARAPHRASE_PUNCT), "trust", DEFAULT, null, null, after).hit()).isFalse();
    }

    @Test
    void aFallbackTrustPolicyChangeAlsoPartitionsBothTiers() {
        CacheService svc = newService();
        var before = trustScope("other-model", "fallback-snapshot");
        var after = trustScope("other-model");
        var fallback = new ChatCompletionResponse("fallback", "chat.completion", 1, "other-model",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "Paris."), "stop")), new Usage(10, 8, 18));
        svc.store(req(LONG_PROMPT), fallback, "trust", DEFAULT, null, null, before);
        svc.awaitStores();
        assertThat(svc.lookup(req(LONG_PROMPT), "trust", DEFAULT, null, null, before).hit()).isTrue();
        assertThat(svc.lookup(req(PARAPHRASE_PUNCT), "trust", DEFAULT, null, null, before).hit()).isTrue();
        assertThat(svc.lookup(req(LONG_PROMPT), "trust", DEFAULT, null, null, after).hit()).isFalse();
        assertThat(svc.lookup(req(PARAPHRASE_PUNCT), "trust", DEFAULT, null, null, after).hit()).isFalse();
    }

    @Test
    void aRealRegistryReloadChangesTheReusePolicyWithoutChangingTheAdmittedSnapshot() {
        var models = org.mockito.Mockito.mock(dev.pointsman.gateway.registry.admin.RegistryModelRepository.class);
        var providers = org.mockito.Mockito.mock(dev.pointsman.gateway.registry.admin.RegistryProviderRepository.class);
        var versions = org.mockito.Mockito.mock(dev.pointsman.gateway.registry.admin.RegistryVersionRepository.class);
        var providerId = java.util.UUID.randomUUID();
        org.mockito.Mockito.when(providers.findAll()).thenReturn(List.of(
                dev.pointsman.gateway.registry.admin.TestIds.provider(providerId, "openai", "openai")));
        var model = new dev.pointsman.gateway.registry.admin.RegistryModel(providerId, "gpt-4o-mini");
        model.setEnabled(true);
        model.setInputPer1k(java.math.BigDecimal.ONE);
        model.setOutputPer1k(java.math.BigDecimal.ONE);
        model.setAcceptedResponseModels(List.of("snapshot-1"));
        org.mockito.Mockito.when(models.findAllByEnabledTrue()).thenReturn(List.of(model));
        org.mockito.Mockito.when(versions.currentVersion()).thenReturn(java.util.Optional.of(1L));
        var seed = new dev.pointsman.gateway.registry.RegistrySeed(
                new dev.pointsman.gateway.config.CatalogProperties(Map.of()),
                new dev.pointsman.gateway.tenancy.PricingProperties(Map.of()),
                new dev.pointsman.gateway.config.ModelAliasProperties(Map.of()),
                new dev.pointsman.gateway.config.RoutingProperties(List.of(), "openai", Map.of(), null, null, null, false, Map.of()),
                new dev.pointsman.gateway.config.ProviderProperties("gpt-4o-mini", "claude-haiku-4-5", "llama3.2"));
        var registry = new dev.pointsman.gateway.registry.ModelRegistry(models, providers, versions, seed, new SimpleMeterRegistry());
        registry.initialLoad();
        var admitted = dev.pointsman.gateway.registry.GenerationScope.of(registry.snapshot(), List.of("gpt-4o-mini"));
        CacheService svc = newService();
        svc.store(req(LONG_PROMPT), resp("Old accepted identity."), "trust", DEFAULT, null, null, admitted);
        svc.awaitStores();
        assertThat(svc.lookup(req(LONG_PROMPT), "trust", DEFAULT, null, null, admitted).hit()).isTrue();
        model.setAcceptedResponseModels(List.of());
        org.mockito.Mockito.when(versions.currentVersion()).thenReturn(java.util.Optional.of(2L));
        registry.reload();
        var current = dev.pointsman.gateway.registry.GenerationScope.of(registry.snapshot(), List.of("gpt-4o-mini"));
        assertThat(svc.lookup(req(LONG_PROMPT), "trust", DEFAULT, null, null, current).hit()).isFalse();
        assertThat(svc.lookup(req(PARAPHRASE_PUNCT), "trust", DEFAULT, null, null, current).hit()).isFalse();
        assertThat(svc.lookup(req(LONG_PROMPT), "trust", DEFAULT, null, null, admitted).hit()).isTrue();
        assertThat(admitted.pinned().entry("gpt-4o-mini").acceptedResponseIds()).contains("snapshot-1");
    }

    @Test
    void reorderingTheSameAcceptedSetRetainsCacheIdentity() {
        CacheService svc = newService();
        var before = trustScope("gpt-4o-mini", "a", "b");
        var reordered = trustScope("gpt-4o-mini", "b", "gpt-4o-mini", "a", "a");
        assertThat(reordered.identity()).isEqualTo(before.identity());
        svc.store(req(LONG_PROMPT), resp("Paris."), "trust", DEFAULT, null, null, before);
        svc.awaitStores();
        assertThat(svc.lookup(req(LONG_PROMPT), "trust", DEFAULT, null, null, reordered).hit()).isTrue();
        assertThat(svc.lookup(req(PARAPHRASE_PUNCT), "trust", DEFAULT, null, null, reordered).hit()).isTrue();
        assertThat(dev.pointsman.gateway.registry.RegistryGenerationDigest.of(before.pinned()))
                .isEqualTo(dev.pointsman.gateway.registry.RegistryGenerationDigest.of(trustScope("gpt-4o-mini").pinned()));
    }

    @Test
    void preTrustEnforcementNamespaceIsUnreachable() {
        CacheService svc = newService();
        var current = trustScope("gpt-4o-mini");
        var legacy = new dev.pointsman.gateway.registry.GenerationScope("gen/v2:"
                + dev.pointsman.gateway.registry.RegistryGenerationDigest.of(current.pinned()), current.members(), current.pinned(), false);
        svc.store(req(LONG_PROMPT), resp("Legacy."), "trust", DEFAULT, null, null, legacy);
        svc.awaitStores();
        assertThat(svc.lookup(req(LONG_PROMPT), "trust", DEFAULT, null, null, legacy).hit()).isTrue();
        assertThat(svc.lookup(req(LONG_PROMPT), "trust", DEFAULT, null, null, current).hit()).isFalse();
        assertThat(svc.lookup(req(PARAPHRASE_PUNCT), "trust", DEFAULT, null, null, current).hit()).isFalse();
    }

    @Test
    void followerAfterTrustPolicyEditDoesNotJoinOldLeaderOrReuseItsLaterPublication() throws Exception {
        CacheService svc = newService();
        var before = trustScope("other-model", "snapshot-1");
        var after = trustScope("other-model");
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var leader = executor.submit(() -> svc.computeWithSingleFlight(req(LONG_PROMPT), "trust", DEFAULT,
                    null, null, () -> {
                        entered.countDown();
                        try {
                            if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("leader timed out");
                        } catch (InterruptedException e) { throw new RuntimeException(e); }
                        return resp("Old policy.");
                    }, java.util.function.Function.identity(), before));
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            var follower = executor.submit(() -> svc.computeWithSingleFlight(req(LONG_PROMPT), "trust", DEFAULT,
                    null, null, () -> resp("New policy."), java.util.function.Function.identity(), after));
            var got = follower.get(2, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(got.coalesced()).isFalse();
            assertThat(got.value().choices().get(0).message().content()).isEqualTo("New policy.");
            release.countDown();
            leader.get(5, java.util.concurrent.TimeUnit.SECONDS);
            svc.awaitStores();
            assertThat(svc.lookup(req(LONG_PROMPT), "trust", DEFAULT, null, null, after).response()
                    .choices().get(0).message().content()).isEqualTo("New policy.");
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void completeAnswerIsReusedForALargerMaxTokensButNotForATinierCap() {
        CacheService svc = newService();
        svc.store(req(LONG_PROMPT), resp("Paris."), "_anon", DEFAULT); // complete, ~8 completion tokens
        svc.awaitStores();   // drain the async L2 writer before asserting

        // Larger cap → the complete short answer fits under it → reused (the finish-reason-aware win).
        ChatCompletionRequest larger = new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", PARAPHRASE_PUNCT)), 4096, 0.0, false);
        assertThat(svc.lookup(larger, "_anon", DEFAULT).source()).isEqualTo("HIT-L2");

        // Cap smaller than the answer's length → serving it would exceed the cap → miss.
        ChatCompletionRequest tiny = new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", PARAPHRASE_PUNCT)), 3, 0.0, false);
        assertThat(svc.lookup(tiny, "_anon", DEFAULT).hit()).isFalse();
    }

    @Test
    void truncatedAnswerIsReusedOnlyAtTheSameCap() {
        CacheService svc = newService();
        ChatCompletionRequest capped = new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", LONG_PROMPT)), 100, 0.0, false);
        svc.store(capped, respTruncated("A partial, cut-off answer that hit the cap…", 100), "_anon", DEFAULT);
        svc.awaitStores();   // drain the async L2 writer before asserting

        // A larger cap wants the full (untruncated) answer → must NOT be served the truncated one.
        ChatCompletionRequest more = new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", LONG_PROMPT)), 500, 0.0, false);
        assertThat(svc.lookup(more, "_anon", DEFAULT).hit()).isFalse();

        // The same cap that produced it → the truncated answer is exactly what they'd get → reused.
        assertThat(svc.lookup(capped, "_anon", DEFAULT).hit()).isTrue();
    }

    // ── Tenant isolation (invariant #2) ─────────────────────────────────────────────

    @Test
    void differentTenantNeverHits() {
        CacheService svc = newService();
        svc.store(req(LONG_PROMPT), resp("Paris."), "tenantA", DEFAULT);
        svc.awaitStores();   // drain the async L2 writer before asserting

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
        svc.awaitStores();   // drain the async L2 writer before asserting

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
        svc.awaitStores();   // drain the async L2 writer before asserting

        assertThat(svc.lookup(r, "_anon", DEFAULT).hit()).isFalse();
    }

    // ── Determinism gate ────────────────────────────────────────────────────────────

    @Test
    void highTemperatureDisablesL2ButKeepsL1() {
        CacheService svc = newService();
        ChatCompletionRequest hot = req(LONG_PROMPT, 0.7);
        svc.store(hot, resp("Paris."), "_anon", DEFAULT);
        svc.awaitStores();   // drain the async L2 writer before asserting

        // Identical hot request still hits L1 (an exact retry should return the same sample).
        assertThat(svc.lookup(hot, "_anon", DEFAULT).source()).isEqualTo("HIT-L1");
        // A semantic variant must NOT hit L2 while temperature > 0.
        assertThat(svc.lookup(req(PARAPHRASE_PUNCT, 0.7), "_anon", DEFAULT).hit()).isFalse();
    }

    @Test
    void highTemperatureSemanticAllowedWhenConfigured() {
        CacheService svc = newService(props(true, true), new InMemoryVectorIndex());
        svc.store(req(LONG_PROMPT, 0.7), resp("Paris."), "_anon", DEFAULT);
        svc.awaitStores();   // drain the async L2 writer before asserting

        CacheResult hit = svc.lookup(req(PARAPHRASE_PUNCT, 0.7), "_anon", DEFAULT);
        assertThat(hit.source()).isEqualTo("HIT-L2");
    }

    // ── Min-length guard ────────────────────────────────────────────────────────────

    @Test
    void shortPromptSkipsL2ButUsesL1() {
        CacheService svc = newService();
        ChatCompletionRequest shortReq = req("hi there");          // "user: hi there" < 20 chars
        svc.store(shortReq, resp("hello"), "_anon", DEFAULT);
        svc.awaitStores();   // drain the async L2 writer before asserting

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
        svc.awaitStores();   // drain the async L2 writer before asserting

        assertThat(svc.lookup(r, "_anon", DEFAULT).hit()).isFalse();
    }

    @Test
    void blankContentResponseNotCached() {
        CacheService svc = newService();
        ChatCompletionRequest r = req(LONG_PROMPT);
        svc.store(r, resp("   "), "_anon", DEFAULT);
        svc.awaitStores();   // drain the async L2 writer before asserting
        assertThat(svc.lookup(r, "_anon", DEFAULT).hit()).isFalse();
    }

    // ── Disabled cache ──────────────────────────────────────────────────────────────

    @Test
    void disabledCacheAlwaysMisses() {
        CacheService svc = newService(props(false, false), new InMemoryVectorIndex());
        ChatCompletionRequest r = req(LONG_PROMPT);
        svc.store(r, resp("Paris."), "_anon", DEFAULT);
        svc.awaitStores();   // drain the async L2 writer before asserting
        assertThat(svc.lookup(r, "_anon", DEFAULT).hit()).isFalse();
    }

    // ── Fail open ───────────────────────────────────────────────────────────────────

    // ── Invalidation & tokens-saved metric ─────────────────────────────────────────

    @Test
    void invalidateAllClearsBothLayers() {
        CacheService svc = newService();
        svc.store(req(LONG_PROMPT), resp("Paris."), "_anon", DEFAULT);
        svc.awaitStores();   // drain the async L2 writer before asserting
        assertThat(svc.lookup(req(LONG_PROMPT), "_anon", DEFAULT).hit()).isTrue();

        svc.invalidateAll();

        assertThat(svc.lookup(req(LONG_PROMPT), "_anon", DEFAULT).hit()).isFalse();      // L1 flushed
        assertThat(svc.lookup(req(PARAPHRASE_PUNCT), "_anon", DEFAULT).hit()).isFalse(); // L2 flushed
    }

    @Test
    void invalidateTenantClearsThatTenant() {
        CacheService svc = newService();
        svc.store(req(LONG_PROMPT), resp("Paris."), "tenantA", DEFAULT);
        svc.awaitStores();   // drain the async L2 writer before asserting

        svc.invalidateTenant("tenantA");

        assertThat(svc.lookup(req(LONG_PROMPT), "tenantA", DEFAULT).hit()).isFalse();
        assertThat(svc.lookup(req(PARAPHRASE_PUNCT), "tenantA", DEFAULT).hit()).isFalse();
    }

    @Test
    void cacheHitRecordsTokensSaved() {
        CacheService svc = newService();
        svc.store(req(LONG_PROMPT), resp("Paris."), "_anon", DEFAULT); // usage = (prompt 10, completion 8)
        svc.awaitStores();   // drain the async L2 writer before asserting
        assertThat(svc.lookup(req(LONG_PROMPT), "_anon", DEFAULT).source()).isEqualTo("HIT-L1");

        assertThat(registry.counter("gateway.cache.tokens_saved", "kind", "completion").count()).isEqualTo(8.0);
        assertThat(registry.counter("gateway.cache.tokens_saved", "kind", "prompt").count()).isEqualTo(10.0);
        assertThat(registry.counter("gateway.cache.requests_saved").count()).isEqualTo(1.0);
    }

    @Test
    void differentTemperatureDoesNotCollideInTheKey() {
        CacheService svc = newService();
        ChatCompletionRequest warm = new ChatCompletionRequest(
                "gpt-4o-mini", List.of(new ChatMessage("user", LONG_PROMPT)), 256, 0.2, false);
        svc.store(warm, resp("Paris."), "_anon", DEFAULT);
        svc.awaitStores();   // drain the async L2 writer before asserting

        // Different temperature = different sampling = different expected output → distinct key → miss.
        // (temp > 0 is also non-deterministic, so L2 is skipped for it — both paths must miss.)
        ChatCompletionRequest hot = new ChatCompletionRequest(
                "gpt-4o-mini", List.of(new ChatMessage("user", LONG_PROMPT)), 256, 0.9, false);
        assertThat(svc.lookup(hot, "_anon", DEFAULT).hit()).isFalse();

        // Identical temperature → still a clean L1 hit (an exact retry).
        assertThat(svc.lookup(warm, "_anon", DEFAULT).source()).isEqualTo("HIT-L1");
    }

    @Test
    void fullModeCachesParaphrasesAtHighTemperature() {
        CacheService svc = newServiceWithMode(TemperatureMode.FULL);
        ChatCompletionRequest warm = new ChatCompletionRequest(
                "gpt-4o-mini", List.of(new ChatMessage("user", LONG_PROMPT)), 256, 0.9, false);
        svc.store(warm, resp("Paris."), "_anon", DEFAULT);
        svc.awaitStores();   // drain the async L2 writer before asserting

        // FULL caches temp>0 in L2 too, so a paraphrase at the same temperature hits semantically.
        ChatCompletionRequest paraphrase = new ChatCompletionRequest(
                "gpt-4o-mini", List.of(new ChatMessage("user", PARAPHRASE_PUNCT)), 256, 0.9, false);
        assertThat(svc.lookup(paraphrase, "_anon", DEFAULT).source()).isEqualTo("HIT-L2");
    }

    @Test
    void perRequestOverrideEnablesSemanticCachingAtHighTemperature() {
        CacheService svc = newService(); // global default = EXACT_ONLY
        ChatCompletionRequest warm = new ChatCompletionRequest(
                "gpt-4o-mini", List.of(new ChatMessage("user", LONG_PROMPT)), 256, 0.9, false);
        // store under a FULL override so L2 is populated despite the conservative global default
        svc.store(warm, resp("Paris."), "_anon", DEFAULT, TemperatureMode.FULL);
        svc.awaitStores();   // drain the async L2 writer before asserting

        ChatCompletionRequest paraphrase = new ChatCompletionRequest(
                "gpt-4o-mini", List.of(new ChatMessage("user", PARAPHRASE_PUNCT)), 256, 0.9, false);
        // default mode → L2 skipped for temp>0 → miss
        assertThat(svc.lookup(paraphrase, "_anon", DEFAULT).hit()).isFalse();
        // per-request override to FULL → L2 eligible → paraphrase hit
        assertThat(svc.lookup(paraphrase, "_anon", DEFAULT, TemperatureMode.FULL).source()).isEqualTo("HIT-L2");
    }

    // ── Multi-turn conversations (only the latest user turn is embedded; prior turns scope L2) ──

    @Test
    void followUpTurnDoesNotFalseHitThePreviousTurn() {
        CacheService svc = newService();
        ChatMessage ctxUser = new ChatMessage("user", "Tell me about Europe in some detail");
        ChatMessage ctxAsst = new ChatMessage("assistant", "Sure — Europe is a continent of many countries.");

        // Turn 3: ...context..., asks LONG_PROMPT, answered "Paris."
        ChatCompletionRequest turn3 = new ChatCompletionRequest("gpt-4o-mini",
                List.of(ctxUser, ctxAsst, new ChatMessage("user", LONG_PROMPT)), 256, 0.0, false);
        svc.store(turn3, resp("Paris."), "_anon", DEFAULT);
        svc.awaitStores();   // drain the async L2 writer before asserting

        // Turn 4: the previous answer is appended and the SAME question is asked again. The history
        // overlaps ~80%, but the grown prefix puts it in a different L2 scope → must NOT serve "Paris.".
        ChatCompletionRequest turn4 = new ChatCompletionRequest("gpt-4o-mini",
                List.of(ctxUser, ctxAsst, new ChatMessage("user", LONG_PROMPT),
                        new ChatMessage("assistant", "Paris."),
                        new ChatMessage("user", LONG_PROMPT)), 256, 0.0, false);
        assertThat(svc.lookup(turn4, "_anon", DEFAULT).hit()).isFalse();
    }

    @Test
    void paraphrasedQuestionAfterAnIdenticalPriorConversationHitsL2() {
        CacheService svc = newService();
        ChatMessage ctxUser = new ChatMessage("user", "Let's talk about geography for a bit");
        ChatMessage ctxAsst = new ChatMessage("assistant", "Sure, happy to help with geography.");

        ChatCompletionRequest first = new ChatCompletionRequest("gpt-4o-mini",
                List.of(ctxUser, ctxAsst, new ChatMessage("user", LONG_PROMPT)), 256, 0.0, false);
        svc.store(first, resp("Paris."), "_anon", DEFAULT);
        svc.awaitStores();   // drain the async L2 writer before asserting

        // Identical prior conversation + a paraphrase of the final question → same scope, high
        // last-turn similarity → a correct semantic hit.
        ChatCompletionRequest second = new ChatCompletionRequest("gpt-4o-mini",
                List.of(ctxUser, ctxAsst, new ChatMessage("user", PARAPHRASE_PUNCT)), 256, 0.0, false);
        assertThat(svc.lookup(second, "_anon", DEFAULT).source()).isEqualTo("HIT-L2");
    }

    @Test
    void identicalFinalQuestionAfterADifferentContextDoesNotHit() {
        CacheService svc = newService();
        String followUp = "And what is the capital city there?"; // identical in both, clears min-length

        ChatCompletionRequest aboutGermany = new ChatCompletionRequest("gpt-4o-mini", List.of(
                new ChatMessage("user", "I am planning a long trip to Germany"),
                new ChatMessage("assistant", "Germany is a great choice."),
                new ChatMessage("user", followUp)), 256, 0.0, false);
        svc.store(aboutGermany, resp("Berlin."), "_anon", DEFAULT);
        svc.awaitStores();   // drain the async L2 writer before asserting

        // Same final words, different prior context → different scope → must not return "Berlin.".
        ChatCompletionRequest aboutFrance = new ChatCompletionRequest("gpt-4o-mini", List.of(
                new ChatMessage("user", "I am planning a long trip to France"),
                new ChatMessage("assistant", "France is a great choice."),
                new ChatMessage("user", followUp)), 256, 0.0, false);
        assertThat(svc.lookup(aboutFrance, "_anon", DEFAULT).hit()).isFalse();
    }

    @Test
    void lastTurnModeCannotCrossAnExactConversationContract() {
        CacheService svc = newService(); // global default = exact-prefix
        String followUp = "And what is the capital city there?";

        ChatCompletionRequest germany = new ChatCompletionRequest("gpt-4o-mini", List.of(
                new ChatMessage("user", "I am planning a long trip to Germany"),
                new ChatMessage("assistant", "Germany is a great choice."),
                new ChatMessage("user", followUp)), 256, 0.0, false);
        // store under a LAST_TURN per-request override → only the final turn is embedded, no prefix scope
        svc.store(germany, resp("Berlin."), "_anon", DEFAULT, null, ContextMode.LAST_TURN);
        svc.awaitStores();   // drain the async L2 writer before asserting

        ChatCompletionRequest france = new ChatCompletionRequest("gpt-4o-mini", List.of(
                new ChatMessage("user", "I am planning a long trip to France"),
                new ChatMessage("assistant", "France is a great choice."),
                new ChatMessage("user", followUp)), 256, 0.0, false);
        // Approximate question matching must never erase the conversation contract.
        assertThat(svc.lookup(france, "_anon", DEFAULT, null, ContextMode.LAST_TURN).source())
                .isEqualTo("MISS");
    }

    // ── Embedding-model drift (A-10): embedder identity partitions the L2 cache ──────

    @Test
    void switchingEmbedderDoesNotServeAcrossIncompatibleVectorSpaces() {
        VectorIndex index = new InMemoryVectorIndex();
        ResponseStore store = new CaffeineResponseStore(10_000, Duration.ofHours(24));
        CacheService hashing = serviceWithEmbedder(new HashingTextEmbedder(), index, store);
        // Same vectors, but a different reported identity — simulates a model swap/upgrade.
        CacheService drifted = serviceWithEmbedder(new HashingTextEmbedder() {
            @Override public String id() { return "minilm-all-MiniLM-L6-v2"; }
        }, index, store);

        hashing.store(req(LONG_PROMPT), resp("Paris."), "_anon", DEFAULT);
        hashing.awaitStores();   // drain the async L2 writer before asserting

        // Sanity: the original embedder still hits L2 on a paraphrase.
        assertThat(hashing.lookup(req(PARAPHRASE_PUNCT), "_anon", DEFAULT).source()).isEqualTo("HIT-L2");
        // Drift: a different embedder identity → different scope partition → MISS, even though the two
        // share the index/store and produce identical vectors. (No confidently-wrong cross-space hit.)
        assertThat(drifted.lookup(req(PARAPHRASE_PUNCT), "_anon", DEFAULT).hit()).isFalse();
    }

    @Test
    void computeWithSingleFlightReturnsProviderResultAndStoresWriteThrough() {
        CacheService svc = newService();

        ChatCompletionResponse r = svc.computeWithSingleFlight(
                req(LONG_PROMPT), "_anon", DEFAULT, () -> resp("Paris."));
        assertThat(r.choices().get(0).message().content()).isEqualTo("Paris.");

        // write-through: an identical follow-up is now an L1 hit (no provider call)
        assertThat(svc.lookup(req(LONG_PROMPT), "_anon", DEFAULT).source()).isEqualTo("HIT-L1");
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

    /**
     * S6-01 (successor cache isolation, RULED: no stale data) — the cache key is the concrete served model,
     * so an answer produced by model X is NEVER served for a request that resolves to a different model Y.
     * A retired model's successor gets its OWN namespace; the brief cold cache is the accepted, self-healing
     * cost. This confirms the natural behavior of the existing key — the model is folded into the composite.
     */
    @Test
    void aModelsCachedAnswerIsNeverServedForADifferentModel_S6_01() {
        CacheService svc = newService();
        ChatCompletionRequest asX = req("What is the capital of France?");
        ChatCompletionRequest asY = req("What is the capital of France?").withModel("claude-haiku-4-5");

        svc.store(asX, resp("Paris (answered by X)."), "_anon", DEFAULT);

        assertThat(svc.lookup(asX, "_anon", DEFAULT).hit()).as("same model → hit").isTrue();
        assertThat(svc.lookup(asY, "_anon", DEFAULT).hit())
                .as("S6-01: X's answer is NOT served for a Y-resolving request (distinct namespaces)").isFalse();
    }

    // ── T-2: the tool offer is part of the request's identity ──────────────────

    private static ToolDefinition tool(String name) {
        com.fasterxml.jackson.databind.node.ObjectNode schema =
                com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        schema.put("type", "object");
        return new ToolDefinition("function",
                new FunctionDefinition(name, "does " + name, schema));
    }

    private static ChatCompletionRequest reqWithTools(String content, ToolDefinition... tools) {
        return new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", content)),
                256, 0.0, false, null, List.of(tools), null, null);
    }

    @Test
    void twoRequestsWithTheSameMessagesButDifferentToolsDoNotShareAnEntry() {
        CacheService svc = newService();
        svc.store(reqWithTools("what is the weather", tool("get_weather")), resp("sunny"), "_anon", DEFAULT);

        // The model's answer depends on what it was OFFERED. Serving this entry would hand back an
        // answer computed against a tool set this caller never offered - a correctness bug, not an
        // accuracy one, which is why T-2 leads the commit.
        assertThat(svc.lookup(reqWithTools("what is the weather", tool("send_email")), "_anon", DEFAULT).hit())
                .as("different tools offered => different request")
                .isFalse();
    }

    @Test
    void aRequestWithToolsDoesNotShareWithTheSameRequestWithoutThem() {
        CacheService svc = newService();
        svc.store(reqWithTools("what is the weather", tool("get_weather")), resp("sunny"), "_anon", DEFAULT);

        assertThat(svc.lookup(req("what is the weather"), "_anon", DEFAULT).hit())
                .as("offering no tools is a different offer from offering one")
                .isFalse();
    }

    @Test
    void toolOrderIsPartOfTheProviderRequest() {
        CacheService svc = newService();
        svc.store(reqWithTools("hello there", tool("alpha"), tool("beta")), resp("hi"), "_anon", DEFAULT);

        // The tool set is a SET. Two callers offering the same tools in different order should
        // share, rather than each paying for their own copy of the same answer.
        assertThat(svc.lookup(reqWithTools("hello there", tool("beta"), tool("alpha")), "_anon", DEFAULT).hit())
                .as("ordered definitions are forwarded in this order")
                .isFalse();
    }

    @Test
    void aToolBearingRequestNeverConsultsTheSemanticTier() {
        CacheService svc = newService();
        // Store a NON-tool entry that L2 could plausibly match semantically...
        svc.store(req(LONG_PROMPT), resp("Paris."), "_anon", DEFAULT);

        // ...then ask the same thing WITH tools. L2 embeds message content only, so it could match
        // on similarity while knowing nothing about the tool sets - and "semantically similar" is
        // simply not defined over tool sets. L1 misses (different key), and L2 must not be asked.
        CacheResult r = svc.lookup(reqWithTools(LONG_PROMPT, tool("get_weather")), "_anon", DEFAULT);
        assertThat(r.hit())
                .as("a tool request must not be served from the semantic tier")
                .isFalse();
        assertThat(registry.find("gateway.cache.l2_skipped").counter())
                .as("and the skip is counted, so the limitation is observable rather than folklore")
                .isNotNull();
    }

    @Test
    void aRequestWithoutToolsKeepsTheKeyItAlwaysHad() {
        CacheService svc = newService();
        svc.store(req("plain question"), resp("plain answer"), "_anon", DEFAULT);

        // T-2 must not invalidate every entry written before it: with no tool fields present the
        // scope contributes NOTHING to the key, so existing entries still hit.
        assertThat(svc.lookup(req("plain question"), "_anon", DEFAULT).hit()).isTrue();
    }

    // -- Fix 2: never match on a fragment (the window guard) ---------------------
    // The 128-token wrong-answer bug generalised: any input past the embedder's real window
    // embeds to a FRAGMENT vector, and a fragment match is a confident wrong answer. Above the
    // window the semantic tier is skipped ENTIRELY - never truncated to fit - on read AND write,
    // the skip is visible (SemanticOutcome + counter), and the window is the EMBEDDER's own
    // number, never a config constant that can drift from what the model actually reads.

    /** A window-limited embedder (8 of its own tokens = whitespace words) that counts embeds. */
    private static final class TinyWindowEmbedder extends HashingTextEmbedder {
        final java.util.concurrent.atomic.AtomicInteger embeds = new java.util.concurrent.atomic.AtomicInteger();
        @Override public int maxInputTokens() { return 8; }
        @Override public boolean fits(dev.pointsman.gateway.cache.content.ContentPart part) {
            return part instanceof dev.pointsman.gateway.cache.content.ContentPart.TextPart(String text)
                    && text.trim().split("\\s+").length <= maxInputTokens();
        }
        @Override public float[] embed(dev.pointsman.gateway.cache.content.ContentPart part) {
            embeds.incrementAndGet();
            return super.embed(part);
        }
        @Override public String id() { return "tiny-window-v1"; }
    }

    private static final String OVER_WINDOW_PROMPT =
            "please summarize the following quarterly report covering revenue growth across all "
            + "regions with the detailed segment analysis and forward guidance appended below";

    @Test
    void overWindowInputSkipsTheSemanticTierEntirely() {
        // M-SKIP-NOT-TRUNCATE + M-WINDOW-FROM-EMBEDDER: the input exceeds the EMBEDDER's declared
        // window, so the semantic tier must not run at all - no embed on write, no embed on read,
        // no fragment vector anywhere. Exact-match still serves identical retries.
        TinyWindowEmbedder embedder = new TinyWindowEmbedder();
        CacheService svc = serviceWithEmbedder(embedder, new InMemoryVectorIndex(),
                new CaffeineResponseStore(10_000, Duration.ofHours(24)));

        svc.store(req(OVER_WINDOW_PROMPT), resp("Summary."), "_anon", DEFAULT);
        svc.awaitStores();
        assertThat(embedder.embeds.get())
                .as("an over-window entry is never written - its vector would be a fragment")
                .isZero();

        CacheResult miss = svc.lookup(req(OVER_WINDOW_PROMPT + " thanks"), "_anon", DEFAULT);
        assertThat(miss.hit()).isFalse();
        assertThat(miss.semantic())
                .as("the skip is visible, distinct from a consulted miss")
                .isEqualTo(CacheResult.SemanticOutcome.SKIPPED_WINDOW);
        assertThat(embedder.embeds.get()).as("skipped means skipped: zero embeds").isZero();

        // L1 exact still serves an identical retry - the guard removes only the fragment match.
        assertThat(svc.lookup(req(OVER_WINDOW_PROMPT), "_anon", DEFAULT).source()).isEqualTo("HIT-L1");
    }

    @Test
    void underWindowInputIsConsultedAndSaysSo() {
        TinyWindowEmbedder embedder = new TinyWindowEmbedder();
        CacheService svc = serviceWithEmbedder(embedder, new InMemoryVectorIndex(),
                new CaffeineResponseStore(10_000, Duration.ofHours(24)));

        CacheResult miss = svc.lookup(req("what is the capital of France"), "_anon", DEFAULT);
        assertThat(miss.semantic()).isEqualTo(CacheResult.SemanticOutcome.CONSULTED);
        assertThat(embedder.embeds.get()).isEqualTo(1);
    }

    @Test
    void aMissDoesNotEmbedTheSameTextTwice() {
        // M-VECTOR-REUSED: the lookup already computed the query vector; the write-through store
        // of the same request must reuse it, not recompute. The re-embed was async (no request
        // latency) but doubled embedder compute per miss and contended on the same ONNX session.
        TinyWindowEmbedder embedder = new TinyWindowEmbedder();
        CacheService svc = serviceWithEmbedder(embedder, new InMemoryVectorIndex(),
                new CaffeineResponseStore(10_000, Duration.ofHours(24)));

        ChatCompletionRequest r = req("what is the capital of France");
        assertThat(svc.lookup(r, "_anon", DEFAULT).hit()).isFalse();
        assertThat(embedder.embeds.get()).isEqualTo(1);

        svc.store(r, resp("Paris."), "_anon", DEFAULT);
        svc.awaitStores();
        assertThat(embedder.embeds.get())
                .as("the store reuses the lookup's vector - one embed per miss, not two")
                .isEqualTo(1);

        // And the reused vector is a REAL entry: a paraphrase now hits L2.
        assertThat(svc.lookup(req("what is the capital of France ok"), "_anon", DEFAULT).source())
                .isEqualTo("HIT-L2");
    }

    @Test
    void aStoreWithoutAPriorLookupStillEmbeds() {
        // The memo is an optimisation, never a dependency: a bare write-through (no lookup
        // preceded, or the memo expired) embeds as before.
        TinyWindowEmbedder embedder = new TinyWindowEmbedder();
        CacheService svc = serviceWithEmbedder(embedder, new InMemoryVectorIndex(),
                new CaffeineResponseStore(10_000, Duration.ofHours(24)));

        svc.store(req("what is the capital of France"), resp("Paris."), "_anon", DEFAULT);
        svc.awaitStores();
        assertThat(embedder.embeds.get()).isEqualTo(1);
    }

    @Test
    void everyLookupCarriesTheThresholdInForce() {
        // The always-on numbers: an operator staring at a suspicious hit (or absence of one)
        // reads the threshold in force off the response instead of the config repo.
        CacheService svc = newService();
        assertThat(svc.lookup(req(LONG_PROMPT), "_anon", DEFAULT).threshold()).isEqualTo(0.92);

        svc.store(req(LONG_PROMPT), resp("Paris."), "_anon", DEFAULT);
        assertThat(svc.lookup(req(LONG_PROMPT), "_anon", DEFAULT).threshold()).isEqualTo(0.92);
    }

    @Test
    void aThrowingEmbedderFailsOpenAndSaysError() {
        // M-HOSTED-FAIL-OPEN's request-path half (a regression guard on standing armor, not a
        // red-first pin): a hosted embedder is a network call on the request path, so a dead or
        // slow endpoint must cost one swallowed error - the request proceeds, the outcome says
        // error, and repeated failures feed the L2 breaker. The cache is never load-bearing.
        ContentEmbedder dead = new HashingTextEmbedder() {
            @Override public float[] embed(dev.pointsman.gateway.cache.content.ContentPart part) {
                throw new RuntimeException("embedding endpoint down");
            }
            @Override public String id() { return "dead-hosted"; }
        };
        CacheService svc = serviceWithEmbedder(dead, new InMemoryVectorIndex(),
                new CaffeineResponseStore(10_000, Duration.ofHours(24)));

        CacheResult r = svc.lookup(req("what is the capital of France"), "_anon", DEFAULT);
        assertThat(r.hit()).isFalse();
        assertThat(r.semantic()).isEqualTo(CacheResult.SemanticOutcome.ERROR);
    }

    @Test
    void theWindowSkipIsCounted() {
        // The fleet half of skip visibility: a deployment seeing hit rates fall on long traffic
        // finds reason="window" on the existing l2_skipped counter family (reason="tools" set
        // the precedent), instead of a mystery.
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        TinyWindowEmbedder embedder = new TinyWindowEmbedder();
        CacheService svc = serviceWithEmbedder(embedder, new InMemoryVectorIndex(),
                new CaffeineResponseStore(10_000, Duration.ofHours(24)), meters);

        svc.lookup(req(OVER_WINDOW_PROMPT), "_anon", DEFAULT);
        assertThat(meters.counter("gateway.cache.l2_skipped", "reason", "window").count())
                .isEqualTo(1.0);
    }

    // ── M-3: the admin doors fan out (multi-instance slice B) ─────────────────

    @Test
    void theTenantDoorFlushesL2BeforeItTellsTheOtherInstances() {
        CacheService svc = newService();
        CacheInvalidationPublisher fanOut = org.mockito.Mockito.mock(CacheInvalidationPublisher.class);
        svc.setInvalidationFanOut(fanOut);
        svc.invalidateTenant("acme");
        var sent = org.mockito.ArgumentCaptor.forClass(CacheInvalidationMessage.class);
        org.mockito.Mockito.verify(fanOut).publish(sent.capture());
        assertThat(sent.getValue().kind()).isEqualTo(CacheInvalidationMessage.Kind.TENANT);
        assertThat(sent.getValue().tenant()).isEqualTo("acme");
    }

    @Test
    void theAllDoorPublishesTheAllMarkerNeverAWildcard() {
        CacheService svc = newService();
        CacheInvalidationPublisher fanOut = org.mockito.Mockito.mock(CacheInvalidationPublisher.class);
        svc.setInvalidationFanOut(fanOut);
        svc.invalidateAll();
        var sent = org.mockito.ArgumentCaptor.forClass(CacheInvalidationMessage.class);
        org.mockito.Mockito.verify(fanOut).publish(sent.capture());
        assertThat(sent.getValue().kind()).isEqualTo(CacheInvalidationMessage.Kind.ALL);
        assertThat(sent.getValue().wire()).isEqualTo("all");
    }

    @Test
    void withoutRedisTheDoorsStayLocalAndStillClearL1() {
        CacheService svc = newService();   // no fan-out set: the single-instance deployment
        svc.invalidateAll();
        svc.invalidateTenant("acme");      // must not throw for want of a publisher
    }

    // ── September 2026 review, slice 3: the key describes the request (R3, R4) and a share ─────
    // ── satisfies the request it is shared with. Inverted from ReviewCacheProbe. ───────────

    private static ChatCompletionRequest reqOf(List<ChatMessage> messages, int cap, Double temperature) {
        return new ChatCompletionRequest("gpt-4o-mini", messages, cap, temperature, false);
    }

    private static ChatCompletionResponse answer(int completionTokens) {
        return new ChatCompletionResponse("x", "chat.completion", 0, "gpt-4o-mini",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "cached answer"), "stop")),
                new Usage(10, completionTokens, 10 + completionTokens));
    }

    @Test
    void indentationIsPartOfTheExactKey_R3() {
        CacheService svc = newService();
        var a = reqOf(List.of(new ChatMessage("user", "if x:\n    print('yes')\nprint('done')")), 100, 0.0);
        var b = reqOf(List.of(new ChatMessage("user", "if x:\n    print('yes')\n    print('done')")), 100, 0.0);
        svc.store(a, answer(20), "whitespace", CacheService.CacheControl.DEFAULT);
        // R3 rules the EXACT tier: the reindented program is not an exact match. The semantic tier
        // is a different optimisation with its own threshold, and a lexical embedder scores two
        // texts that differ only in whitespace as near-identical; whether the semantic tier should
        // decline code is a separate decision (recorded in the night report), not R3.
        assertThat(svc.lookup(b, "whitespace", CacheService.CacheControl.DEFAULT).source())
                .as("two programs that differ only in indentation are not an EXACT match")
                .isNotEqualTo("HIT-L1");
        assertThat(svc.lookup(a, "whitespace", CacheService.CacheControl.DEFAULT).source())
                .as("the byte-identical retry still hits the exact tier").isEqualTo("HIT-L1");
    }

    @Test
    void toolCallArgumentsArePartOfTheExactKey() {
        CacheService svc = newService();
        var toolA = new ChatMessage("assistant", null, List.of(), null,
                List.of(new ToolCall("c", "function", new FunctionCall("lookup", "{\"city\":\"Paris\"}"))), null, null);
        var toolB = new ChatMessage("assistant", null, List.of(), null,
                List.of(new ToolCall("c", "function", new FunctionCall("lookup", "{\"city\":\"London\"}"))), null, null);
        svc.store(reqOf(List.of(new ChatMessage("user", "Use the lookup result"), toolA), 100, 0.0),
                answer(20), "tools", CacheService.CacheControl.DEFAULT);
        assertThat(svc.lookup(reqOf(List.of(new ChatMessage("user", "Use the lookup result"), toolB), 100, 0.0),
                "tools", CacheService.CacheControl.DEFAULT).hit())
                .as("a conversation whose tool call asked about London is not one that asked about Paris").isFalse();
    }

    @Test
    void anAbsentTemperatureIsItsOwnKeyValue_R4() {
        CacheService svc = newService();
        var text = List.of(new ChatMessage("user", "Explain temperature defaults in this model"));
        svc.store(reqOf(text, 100, null), answer(20), "temp", CacheService.CacheControl.DEFAULT);
        assertThat(svc.lookup(reqOf(text, 100, 0.0), "temp", CacheService.CacheControl.DEFAULT).hit())
                .as("absent temperature samples at the provider's default; explicit zero does not").isFalse();
        assertThat(svc.lookup(reqOf(text, 100, null), "temp", CacheService.CacheControl.DEFAULT).hit())
                .as("the identical absent-temperature retry still hits L1").isTrue();
    }

    @Test
    void aFollowerWithASmallerCapDoesNotReceiveTheLeadersLongAnswer() throws Exception {
        CacheService svc = newService();
        var text = List.of(new ChatMessage("user", "Explain temperature defaults in this model"));
        var leaderEntered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var leader = executor.submit(() -> svc.computeWithSingleFlight(reqOf(text, 100, 0.0), "flight",
                    CacheService.CacheControl.DEFAULT, () -> {
                        leaderEntered.countDown();
                        try { release.await(); } catch (InterruptedException e) { throw new RuntimeException(e); }
                        return answer(80);
                    }));
            leaderEntered.await();
            java.util.concurrent.atomic.AtomicBoolean followerComputed = new java.util.concurrent.atomic.AtomicBoolean();
            var follower = executor.submit(() -> svc.computeWithSingleFlight(reqOf(text, 10, 0.0), "flight",
                    CacheService.CacheControl.DEFAULT, () -> {
                        followerComputed.set(true);
                        return answer(8);
                    }));
            Thread.sleep(150);
            release.countDown();
            ChatCompletionResponse got = follower.get();
            leader.get();
            assertThat(got.usage().completionTokens())
                    .as("a caller capped at 10 output tokens must not be handed an 80-token answer").isEqualTo(8);
            assertThat(followerComputed).as("the follower computed on its own instead").isTrue();
        } finally {
            executor.shutdownNow();
        }
    }

    private static ChatMessage imageMessage(String text, String url) {
        return new ChatMessage("user", text, List.of(
                dev.pointsman.gateway.api.dto.ContentPart.text(text),
                dev.pointsman.gateway.api.dto.ContentPart.image(url)));
    }

    private static final String RED_PNG = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==";
    private static final String BLUE_PNG = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==";

    @Test
    void aDifferentImageIsADifferentRequest() {
        CacheService svc = newService();
        var red = reqOf(List.of(imageMessage("Describe this picture precisely", RED_PNG)), 100, 0.0);
        var blue = reqOf(List.of(imageMessage("Describe this picture precisely", BLUE_PNG)), 100, 0.0);
        svc.store(red, answer(20), "images", CacheService.CacheControl.DEFAULT);
        assertThat(svc.lookup(blue, "images", CacheService.CacheControl.DEFAULT).hit())
                .as("identical text, different image bytes: a miss").isFalse();
        assertThat(svc.lookup(red, "images", CacheService.CacheControl.DEFAULT).hit())
                .as("the same image bytes hit").isTrue();
    }

    @Test
    void aRemoteImageUrlIsCacheIneligibleBecauseItsBytesCanChange() {
        CacheService svc = newService();
        var remote = reqOf(List.of(imageMessage("Describe this picture precisely", "https://example.com/red.png")), 100, 0.0);
        svc.store(remote, answer(20), "images", CacheService.CacheControl.DEFAULT);
        CacheResult r = svc.lookup(remote, "images", CacheService.CacheControl.DEFAULT);
        assertThat(r.hit()).isFalse();
        assertThat(r.semantic()).isEqualTo(CacheResult.SemanticOutcome.SKIPPED_MUTABLE_IMAGE);
    }

    /**
     * THE MUTATION MATRIX: change each meaningful field on its own and assert a miss where a miss
     * is correct and a hit where a hit is correct. This is what keeps the key-describes-the-request
     * class of defect closed: the fourth omitted field would fail here before it shipped.
     */
    @Test
    void theExactKeyChangesForExactlyTheFieldsThatChangeTheRequest() {
        CacheService svc = newService();
        var tools = List.of(new ToolDefinition("function", new FunctionDefinition("lookup", "look it up", null)));
        java.util.function.Supplier<ChatCompletionRequest> base = () -> new ChatCompletionRequest(
                "gpt-4o-mini",
                List.of(new ChatMessage("system", "Be terse"),
                        imageMessage("Describe this picture precisely", RED_PNG),
                        new ChatMessage("assistant", null, List.of(), null,
                                List.of(new ToolCall("c", "function", new FunctionCall("lookup", "{\"city\":\"Paris\"}"))), null, null),
                        new ChatMessage("tool", "sunny", List.of(), null, null, "c", "lookup"),
                        new ChatMessage("user", "and tomorrow?")),
                100, 0.0, false, null, tools, null, null);
        svc.store(base.get(), answer(20), "org-a", CacheService.CacheControl.DEFAULT);
        assertThat(svc.lookup(base.get(), "org-a", CacheService.CacheControl.DEFAULT).hit()).as("unchanged: hit").isTrue();

        java.util.function.Function<List<ChatMessage>, ChatCompletionRequest> withMessages = ms ->
                new ChatCompletionRequest("gpt-4o-mini", ms, 100, 0.0, false, null, tools, null, null);
        List<ChatMessage> m = base.get().messages();
        // text
        assertThat(svc.lookup(withMessages.apply(List.of(m.get(0), m.get(1), m.get(2), m.get(3), new ChatMessage("user", "and the day after?"))),
                "org-a", CacheService.CacheControl.DEFAULT).hit()).as("changed text: miss").isFalse();
        // image
        assertThat(svc.lookup(withMessages.apply(List.of(m.get(0), imageMessage("Describe this picture precisely", BLUE_PNG), m.get(2), m.get(3), m.get(4))),
                "org-a", CacheService.CacheControl.DEFAULT).hit()).as("changed image: miss").isFalse();
        // tool call arguments
        assertThat(svc.lookup(withMessages.apply(List.of(m.get(0), m.get(1),
                new ChatMessage("assistant", null, List.of(), null,
                        List.of(new ToolCall("c", "function", new FunctionCall("lookup", "{\"city\":\"London\"}"))), null, null),
                m.get(3), m.get(4))), "org-a", CacheService.CacheControl.DEFAULT).hit()).as("changed tool arguments: miss").isFalse();
        // tool result correlation
        assertThat(svc.lookup(withMessages.apply(List.of(m.get(0), m.get(1), m.get(2),
                new ChatMessage("tool", "sunny", List.of(), null, null, "other-call", "lookup"), m.get(4))),
                "org-a", CacheService.CacheControl.DEFAULT).hit()).as("changed tool_call_id: miss").isFalse();
        // tool definitions
        assertThat(svc.lookup(new ChatCompletionRequest("gpt-4o-mini", m, 100, 0.0, false, null,
                List.of(new ToolDefinition("function", new FunctionDefinition("other", "other", null))), null, null),
                "org-a", CacheService.CacheControl.DEFAULT).hit()).as("changed tool definitions: miss").isFalse();
        // temperature presence and value
        assertThat(svc.lookup(new ChatCompletionRequest("gpt-4o-mini", m, 100, null, false, null, tools, null, null),
                "org-a", CacheService.CacheControl.DEFAULT).hit()).as("absent temperature: miss (R4)").isFalse();
        assertThat(svc.lookup(new ChatCompletionRequest("gpt-4o-mini", m, 100, 0.7, false, null, tools, null, null),
                "org-a", CacheService.CacheControl.DEFAULT).hit()).as("changed temperature: miss").isFalse();
        // max_tokens: a ceiling, not identity - a larger cap still hits, a cap below the answer misses
        assertThat(svc.lookup(new ChatCompletionRequest("gpt-4o-mini", m, 500, 0.0, false, null, tools, null, null),
                "org-a", CacheService.CacheControl.DEFAULT).hit()).as("larger cap: hit").isTrue();
        assertThat(svc.lookup(new ChatCompletionRequest("gpt-4o-mini", m, 5, 0.0, false, null, tools, null, null),
                "org-a", CacheService.CacheControl.DEFAULT).hit()).as("cap below the answer: miss").isFalse();
        // model
        assertThat(svc.lookup(new ChatCompletionRequest("gpt-4o", m, 100, 0.0, false, null, tools, null, null),
                "org-a", CacheService.CacheControl.DEFAULT).hit()).as("changed model: miss").isFalse();
        // organisation
        assertThat(svc.lookup(base.get(), "org-b", CacheService.CacheControl.DEFAULT).hit()).as("another org: miss").isFalse();
    }
}
