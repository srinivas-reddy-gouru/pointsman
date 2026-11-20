package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.cache.content.ContentExtractor;
import dev.pointsman.gateway.cache.content.ContentPart;
import dev.pointsman.gateway.cache.fingerprint.Fingerprinter;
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
import java.util.function.Supplier;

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
    private final SingleFlight singleFlight;
    private final TemperatureCachePolicy temperaturePolicy;
    private final ContextResolver contextResolver;
    private final MeterRegistry metrics;
    private final CacheFailureDiagnostics failureDiagnostics;
    private final CacheHitSampler hitSampler;
    private final io.github.resilience4j.circuitbreaker.CircuitBreaker l2Breaker;
    private final java.util.concurrent.ThreadPoolExecutor l2StoreExecutor;
    private final io.micrometer.core.instrument.Counter storeDropped;
    private final boolean singleFlightEnabled;
    private final dev.pointsman.gateway.observability.GatewayTracing tracing;

    public CacheService(CacheProperties props,
                        ContentExtractor extractor,
                        List<Fingerprinter> fingerprinterBeans,
                        ExactMatchCache l1,
                        SemanticCache l2,
                        SingleFlight singleFlight,
                        TemperatureCachePolicy temperaturePolicy,
                        ContextResolver contextResolver,
                        MeterRegistry metrics,
                        CacheHitSampler hitSampler,
                        io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry breakers,
                        dev.pointsman.gateway.observability.GatewayTracing tracing,
                        @org.springframework.beans.factory.annotation.Value(
                                "${pointsman.cache.single-flight.enabled:true}") boolean singleFlightEnabled,
                        @org.springframework.beans.factory.annotation.Value(
                                "${pointsman.cache.l2.async-store-queue:1000}") int asyncStoreQueue) {
        this(props, extractor, fingerprinterBeans, l1, l2, singleFlight, temperaturePolicy, contextResolver,
                metrics, hitSampler, breakers, tracing, singleFlightEnabled, asyncStoreQueue,
                L2_BREAKER_FAILURE_RATE_PERCENT, L2_BREAKER_OPEN_SECONDS);
    }

    /** Shipped L2 breaker: opens at a 50% failure rate over its window, stays open 5s. The window
     *  shape (20 calls, 10 minimum) is the breaker's statistics, not an operator decision, and stays
     *  compiled in; the two numbers an operator reasons about are lifted (2026-09-02). */
    static final float L2_BREAKER_FAILURE_RATE_PERCENT = 50f;
    static final long L2_BREAKER_OPEN_SECONDS = 5L;

    @org.springframework.beans.factory.annotation.Autowired
    public CacheService(CacheProperties props,
                        ContentExtractor extractor,
                        List<Fingerprinter> fingerprinterBeans,
                        ExactMatchCache l1,
                        SemanticCache l2,
                        SingleFlight singleFlight,
                        TemperatureCachePolicy temperaturePolicy,
                        ContextResolver contextResolver,
                        MeterRegistry metrics,
                        CacheHitSampler hitSampler,
                        io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry breakers,
                        dev.pointsman.gateway.observability.GatewayTracing tracing,
                        @org.springframework.beans.factory.annotation.Value(
                                "${pointsman.cache.single-flight.enabled:true}") boolean singleFlightEnabled,
                        @org.springframework.beans.factory.annotation.Value(
                                "${pointsman.cache.l2.async-store-queue:1000}") int asyncStoreQueue,
                        @org.springframework.beans.factory.annotation.Value("${pointsman.cache.l2.breaker.failure-rate-percent:50}") float l2BreakerFailureRatePercent,
                        @org.springframework.beans.factory.annotation.Value("${pointsman.cache.l2.breaker.open-seconds:5}") long l2BreakerOpenSeconds) {
        this.props = props;
        this.extractor = extractor;
        for (Fingerprinter f : fingerprinterBeans) {
            this.fingerprinters.putIfAbsent(f.modality(), f);
        }
        this.l1 = l1;
        this.l2 = l2;
        this.singleFlight = singleFlight;
        this.temperaturePolicy = temperaturePolicy;
        this.contextResolver = contextResolver;
        this.metrics = metrics;
        this.failureDiagnostics = new CacheFailureDiagnostics(metrics);
        this.hitSampler = hitSampler;
        this.tracing = tracing;
        this.singleFlightEnabled = singleFlightEnabled;
        // L2 armor #1 — the breaker: consecutive L2 failures/timeouts OPEN it and L2 is skipped
        // entirely (lookup → miss, store → drop) for the cooldown, so a sick Redis costs ~zero per
        // request instead of one op-timeout per request. Half-open probes recover it.
        this.l2Breaker = breakers.circuitBreaker("semanticCacheL2",
                io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.custom()
                        .slidingWindowSize(20)
                        .minimumNumberOfCalls(10)
                        .failureRateThreshold(l2BreakerFailureRatePercent)
                        .waitDurationInOpenState(java.time.Duration.ofSeconds(l2BreakerOpenSeconds))
                        .build());
        // L2 armor #2 — the async writer: the response path never pays for the L2 store. One writer
        // thread + a bounded queue; overflow DROPS the write (a lost cache entry, never a slow or
        // blocked response) and counts it.
        this.storeDropped = metrics.counter("gateway.cache.store.dropped");
        this.l2StoreExecutor = new java.util.concurrent.ThreadPoolExecutor(1, 1,
                30, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(Math.max(asyncStoreQueue, 1)),
                r -> {
                    Thread t = new Thread(r, "cache-l2-store");
                    t.setDaemon(true);
                    return t;
                },
                (r, executor) -> storeDropped.increment());
    }

    /** The Redis tier's bound, present only with the Redis vector backend. Setter-injected so the constructor's callers
     *  are unchanged; absent means no bound beyond TTL (the in-memory backend). */
    private volatile L2WriteAdmission l2WriteAdmission;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setL2WriteAdmission(L2WriteAdmission l2WriteAdmission) {
        this.l2WriteAdmission = l2WriteAdmission;
    }

    @jakarta.annotation.PreDestroy
    void shutdownStoreExecutor() {
        l2StoreExecutor.shutdown();
    }

    /**
     * Test seam: blocks until every already-submitted async L2 store has run (single writer thread →
     * FIFO → a sentinel task marks the drain). Production code never calls this — the whole point of
     * the async writer is that the response path never waits.
     */
    void awaitStores() {
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        l2StoreExecutor.execute(latch::countDown);
        try {
            if (!latch.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new IllegalStateException("async L2 store queue did not drain within 5s");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Runs one L2 operation under the breaker with a latency timer. Breaker open → the fallback
     * (miss / no-op) with zero Redis contact; failures feed the breaker AND rethrow into the
     * caller's fail-open catch. The op itself is already bounded by the connection's command
     * timeout, so "slow" converts to "failed" at the budget and never parks a thread.
     */
    private record L2OperationResult<T>(boolean attempted, T value) { }

    private <T> L2OperationResult<T> l2Guarded(String op, java.util.function.Supplier<T> call, T fallback) {
        if (!l2Breaker.tryAcquirePermission()) {
            metrics.counter("gateway.cache.l2.skipped", "op", op).increment();
            return new L2OperationResult<>(false, fallback);
        }
        long start = System.nanoTime();
        try {
            T result = call.get();
            long elapsed = System.nanoTime() - start;
            l2Breaker.onSuccess(elapsed, java.util.concurrent.TimeUnit.NANOSECONDS);
            metrics.timer("gateway.cache.l2.op", "op", op)
                    .record(elapsed, java.util.concurrent.TimeUnit.NANOSECONDS);
            return new L2OperationResult<>(true, result);
        } catch (RuntimeException e) {
            long elapsed = System.nanoTime() - start;
            l2Breaker.onError(elapsed, java.util.concurrent.TimeUnit.NANOSECONDS, e);
            metrics.timer("gateway.cache.l2.op", "op", op)
                    .record(elapsed, java.util.concurrent.TimeUnit.NANOSECONDS);
            throw e;
        }
    }

    // ── Read path ─────────────────────────────────────────────────────────────────

    /** {@link #lookup} with no per-request overrides. */
    public CacheResult lookup(ChatCompletionRequest request, String tenantId, CacheControl control) {
        return lookup(request, tenantId, control, null, null);
    }

    /** {@link #lookup} with a temperature-mode override only. */
    public CacheResult lookup(ChatCompletionRequest request, String tenantId, CacheControl control,
                              TemperatureMode temperatureOverride) {
        return lookup(request, tenantId, control, temperatureOverride, null);
    }

    /**
     * Look up a cached response. Returns {@link CacheResult#miss()} when the cache is disabled,
     * the request opts out of reads, nothing matches, or any internal error occurs (fail open).
     * {@code temperatureOverride} / {@code contextOverride} (from the {@code X-Cache-Temperature-Mode}
     * / {@code X-Cache-Context-Mode} headers) override the global modes for this request; {@code null}
     * uses the configured defaults.
     */
    public CacheResult lookup(ChatCompletionRequest request, String tenantId, CacheControl control,
                              TemperatureMode temperatureOverride, ContextMode contextOverride) {
        return lookup(request, tenantId, control, temperatureOverride, contextOverride, scopeFor(request));
    }

    /**
     * {@link #lookup} under an explicit {@link dev.pointsman.gateway.registry.GenerationScope} (campaign 73, Review 72
     * F1): the scope the request was admitted under, computed once by the caller and passed unchanged to the share and
     * the store, so the three can never see different configurations.
     */
    public CacheResult lookup(ChatCompletionRequest request, String tenantId, CacheControl control,
                              TemperatureMode temperatureOverride, ContextMode contextOverride, dev.pointsman.gateway.registry.GenerationScope scope) {
        if (!props.enabled() || control.skipRead()) {
            return CacheResult.miss(props.enabled()
                    ? CacheResult.SemanticOutcome.BYPASSED
                    : CacheResult.SemanticOutcome.DISABLED);
        }
        // The cache.lookup span carries the same outcome the X-Cache header reports.
        return tracing.in("cache.lookup", span -> {
            // Always-on numbers: every result carries the threshold in force, so a suspicious
            // hit (or a missing one) is judged against the bar it actually faced.
            CacheResult result = doLookup(request, tenantId, control, temperatureOverride, contextOverride, scope)
                    .withThreshold(l2.activeThreshold(Modality.TEXT));
            dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.cache",
                    result.hit() ? result.source() : "MISS");
            return result;
        });
    }

    private CacheResult doLookup(ChatCompletionRequest request, String tenantId, CacheControl control,
                                 TemperatureMode temperatureOverride, ContextMode contextOverride, dev.pointsman.gateway.registry.GenerationScope scope) {
        TemperatureMode mode = temperaturePolicy.effectiveMode(temperatureOverride);
        try {
            metrics.counter("gateway.cache.requests").increment();

            // PROBABILISTIC mode: a temperature-scaled fraction of reads deliberately bypass the cache
            // and recompute, restoring the variety a high temperature asks for (GPTCache behaviour).
            // Deterministic temperatures never skip. The write path still populates the cache.
            if (temperaturePolicy.shouldSkipRead(mode, request.temperature())) {
                metrics.counter("gateway.cache.temperature_skips").increment();
                metrics.counter("gateway.cache.misses").increment();
                return CacheResult.miss(CacheResult.SemanticOutcome.SKIPPED_TEMPERATURE);
            }

            if (ContentExtractor.hasMutableImage(request) || Boolean.TRUE.equals(request.logprobs())) {
                // G02: a remote image URL is an identity the cache cannot hold still.
                metrics.counter("gateway.cache.misses").increment();
                return CacheResult.miss(Boolean.TRUE.equals(request.logprobs())
                        ? CacheResult.SemanticOutcome.SKIPPED_LOGPROBS
                        : CacheResult.SemanticOutcome.SKIPPED_MUTABLE_IMAGE);
            }
            List<ContentPart> parts = extractor.extract(request);

            // L1 — exact
            String key = compositeKey(request, tenantId, parts, scope);
            ChatCompletionResponse l1Hit = l1.get(key);
            if (l1Hit != null && servableForMaxTokens(l1Hit, request.maxTokens())) {
                metrics.counter("gateway.cache.hits", "source", "HIT-L1").increment();
                recordTokensSaved(l1Hit);
                CacheResult r = CacheResult.l1(l1Hit);
                hitSampler.onHit(request, tenantId, r, key);   // similarity metric + FP-grading sample
                return r;
            }

            // L2 — semantic (gated). The context mode decides WHAT is embedded (latest user turn vs a
            // model-condensed conversation) and the prior-context scope key; the answer-contract scope
            // (model + system + temperature + that key) partitions the namespace so a changed contract
            // or conversation can never serve a stale answer. max_tokens is handled by the
            // finish-reason-aware servability check; the temperature mode gates L2 for temperature > 0.
            ContextResolver.ResolvedContext ctx = contextResolver.resolve(request, contextOverride);
            List<ContentPart> queryParts = ctx.embedParts();
            CacheResult.SemanticOutcome semantic = semanticEligibility(request, queryParts, mode);
            if (semantic == CacheResult.SemanticOutcome.CONSULTED) {
                L2OperationResult<Optional<CacheResult>> lookup = l2Guarded("lookup",
                        () -> l2.lookup(queryParts, tenantId, contractScope(request, ctx.scopeKey(), scope),
                                props.l2TtlFor(modelKey(request))),
                        Optional.empty());
                if (!lookup.attempted()) {
                    metrics.counter("gateway.cache.misses").increment();
                    return CacheResult.miss(CacheResult.SemanticOutcome.SKIPPED_CIRCUIT_OPEN);
                }
                Optional<CacheResult> l2Hit = lookup.value();
                if (l2Hit.isPresent() && servableForMaxTokens(l2Hit.get().response(), request.maxTokens())) {
                    CacheResult r = l2Hit.get();
                    metrics.counter("gateway.cache.hits", "source", "HIT-L2").increment();
                    metrics.summary("gateway.cache.similarity_score").record(r.similarity());
                    if (r.similarity() <= props.l2().warnThreshold()) {
                        metrics.counter("gateway.cache.warn_band_hits").increment();
                    }
                    recordTokensSaved(r.response());
                    hitSampler.onHit(request, tenantId, r,
                            contractScope(request, ctx.scopeKey(), scope));   // similarity metric + FP sample
                    return r;
                }
            }

            metrics.counter("gateway.cache.misses").increment();
            return CacheResult.miss(semantic);

        } catch (RuntimeException e) {
            failureDiagnostics.record("lookup", e);
            log.debug("cache lookup failed (failing open to provider): {}", e.toString());
            return CacheResult.miss(CacheResult.SemanticOutcome.ERROR);
        }
    }

    /**
     * Remember an exact L2 replay only AFTER the controller has checked the current caller's
     * allow set/output cap and applied output guardrails. Does not write or refresh L2.
     */
    public void promoteReplay(ChatCompletionRequest request, String tenantId, CacheControl control,
                              CacheResult cached, ChatCompletionResponse guarded) {
        promoteReplay(request, tenantId, control, cached, guarded, scopeFor(request));
    }

    /** {@link #promoteReplay} under the request's admitted scope (campaign 73). */
    public void promoteReplay(ChatCompletionRequest request, String tenantId, CacheControl control,
                              CacheResult cached, ChatCompletionResponse guarded, dev.pointsman.gateway.registry.GenerationScope scope) {
        if (!props.enabled() || control != CacheControl.DEFAULT || !cached.hit()
                || !"HIT-L2".equals(cached.source()) || cached.exactRequestKey() == null
                || guarded == null || !isCacheable(guarded)
                || ContentExtractor.hasMutableImage(request) || Boolean.TRUE.equals(request.logprobs())) {
            return;
        }
        try {
            String key = compositeKey(request, tenantId, extractor.extract(request), scope);
            if (key.equals(cached.exactRequestKey())) {
                l1.put(key, guarded);
            }
        } catch (RuntimeException e) {
            failureDiagnostics.record("store", e);
            log.debug("cache replay promotion failed (ignored): {}", e.toString());
        }
    }

    // ── Write path ────────────────────────────────────────────────────────────────

    /** {@link #store} with no per-request overrides. */
    public void store(ChatCompletionRequest request, ChatCompletionResponse response,
                      String tenantId, CacheControl control) {
        store(request, response, tenantId, control, null, null);
    }

    /** {@link #store} with a temperature-mode override only. */
    public void store(ChatCompletionRequest request, ChatCompletionResponse response,
                      String tenantId, CacheControl control, TemperatureMode temperatureOverride) {
        store(request, response, tenantId, control, temperatureOverride, null);
    }

    /**
     * Write-through after a provider response. No-op when the cache is disabled, the request
     * opted out of writes, the response is non-cacheable, or any internal error occurs.
     * The overrides mirror {@link #lookup}, so the write embeds/scopes exactly as the read did.
     */
    public void store(ChatCompletionRequest request, ChatCompletionResponse response,
                      String tenantId, CacheControl control,
                      TemperatureMode temperatureOverride, ContextMode contextOverride) {
        store(request, response, tenantId, control, temperatureOverride, contextOverride, scopeFor(request));
    }

    /**
     * {@link #store} under the scope the lookup used (campaign 73, Review 72 F1): the keys are the lookup's, never
     * recomputed from a registry that may have changed while the provider worked, and the answer is published only
     * when the model that actually served it belongs to the scope ({@code GenerationScope.publishable}) - a fallback
     * to a model whose setting is not part of the identity is a cache entry not made, counted.
     */
    public void store(ChatCompletionRequest request, ChatCompletionResponse response,
                      String tenantId, CacheControl control,
                      TemperatureMode temperatureOverride, ContextMode contextOverride, dev.pointsman.gateway.registry.GenerationScope scope) {
        if (!props.enabled() || control == CacheControl.NO_STORE) {
            return;
        }
        if (!isCacheable(response) || ContentExtractor.hasMutableImage(request) || Boolean.TRUE.equals(request.logprobs())) {
            return;
        }
        if (!scope.publishable(response.model())) {
            metrics.counter("gateway.cache.store.skipped", "reason", "generation_unbound").increment();
            return;
        }
        TemperatureMode mode = temperaturePolicy.effectiveMode(temperatureOverride);
        try {
            List<ContentPart> parts = extractor.extract(request);

            // L1 — always (even for temperature > 0: an identical retry should still hit).
            String exactKey = compositeKey(request, tenantId, parts, scope);
            l1.put(exactKey, response);

            // L2 — only when the temperature mode allows it and the prompt is long enough. The context
            // mode decides the embed text + prior-context scope key (matching the read), and the
            // per-model L2 TTL applies.
            ContextResolver.ResolvedContext ctx = contextResolver.resolve(request, contextOverride);
            List<ContentPart> queryParts = ctx.embedParts();
            if (semanticEligibility(request, queryParts, mode) == CacheResult.SemanticOutcome.CONSULTED) {
                L2WriteAdmission admission = l2WriteAdmission;
                if (admission != null && !admission.admitsWrite()) {
                    // The Redis tier's bound: a closed write is a cache entry not made, never a slower or refused
                    // response. Counted by why.
                    metrics.counter("gateway.cache.store.skipped", "reason", admission.reason()).increment();
                    return;
                }
                String contract = contractScope(request, ctx.scopeKey(), scope);
                java.time.Duration ttl = props.l2TtlFor(modelKey(request));
                // Fire-and-forget: the response path never waits on Redis. Failures inside the task
                // feed the breaker and are swallowed (a lost cache write, nothing more).
                l2StoreExecutor.execute(() -> {
                    // Rechecked when the write actually runs: a write queued while the guard was open must not land
                    // after it closed. This is the check that holds the guard; the one before queueing only spares the
                    // queue (review of the stores smoke).
                    L2WriteAdmission atWrite = l2WriteAdmission;
                    if (atWrite != null && !atWrite.admitsWrite()) {
                        metrics.counter("gateway.cache.store.skipped", "reason", atWrite.reason()).increment();
                        return;
                    }
                    try {
                        l2Guarded("store", () -> {
                            l2.store(queryParts, tenantId, contract, ttl, response, exactKey);
                            return null;
                        }, null);
                    } catch (RuntimeException e) {
                        failureDiagnostics.record("store", e);
                        log.debug("async cache store failed (ignored): {}", e.toString());
                    }
                });
            }
        } catch (RuntimeException e) {
            failureDiagnostics.record("store", e);
            log.debug("cache store failed (ignored): {}", e.toString());
        }
    }

    // ── Compute path (single-flight) ────────────────────────────────────────────────

    /**
     * Compute a miss through the provider with stampede protection: concurrent <em>identical</em>
     * deterministic requests are coalesced so only one hits the provider, and all share the result
     * (which is also write-through stored). Falls back to a plain compute-and-store when single-flight
     * is disabled, the request opts out of writes, or the request is non-deterministic (where each
     * caller must get its own sample). Fail-open: any single-flight error degrades to a direct compute.
     * This overload takes no per-request overrides.
     */
    public ChatCompletionResponse computeWithSingleFlight(ChatCompletionRequest request, String tenantId,
                                                          CacheControl control,
                                                          Supplier<ChatCompletionResponse> provider) {
        return computeWithSingleFlight(request, tenantId, control, null, null, provider);
    }

    /** {@link #computeWithSingleFlight} with a temperature-mode override only. */
    public ChatCompletionResponse computeWithSingleFlight(ChatCompletionRequest request, String tenantId,
                                                          CacheControl control, TemperatureMode temperatureOverride,
                                                          Supplier<ChatCompletionResponse> provider) {
        return computeWithSingleFlight(request, tenantId, control, temperatureOverride, null, provider);
    }

    public ChatCompletionResponse computeWithSingleFlight(ChatCompletionRequest request, String tenantId,
                                                          CacheControl control, TemperatureMode temperatureOverride,
                                                          ContextMode contextOverride,
                                                          Supplier<ChatCompletionResponse> provider) {
        return computeWithSingleFlight(request, tenantId, control, temperatureOverride, contextOverride,
                provider, java.util.function.Function.identity()).value();
    }

    /**
     * The sharing shape (September 2026 review, R1): the supplier produces any {@code T} that
     * carries the response, {@code responseOf} projects the response to store, and the caller
     * learns whether it was a FOLLOWER and receives the leader's whole {@code T} - so the
     * controller's settlement value (attempt id, usage, cost) travels with the answer and a
     * follower can record a delivery against the leader's attempt rather than a call of its own.
     */
    public <T> SingleFlight.Shared<T> computeWithSingleFlight(
            ChatCompletionRequest request, String tenantId, CacheControl control,
            TemperatureMode temperatureOverride, ContextMode contextOverride,
            Supplier<T> provider, java.util.function.Function<T, ChatCompletionResponse> responseOf) {
        return computeWithSingleFlight(request, tenantId, control, temperatureOverride, contextOverride, provider,
                responseOf, scopeFor(request));
    }

    /** The sharing shape under the request's admitted scope (campaign 73): the flight key and the store use it. */
    public <T> SingleFlight.Shared<T> computeWithSingleFlight(
            ChatCompletionRequest request, String tenantId, CacheControl control,
            TemperatureMode temperatureOverride, ContextMode contextOverride,
            Supplier<T> provider, java.util.function.Function<T, ChatCompletionResponse> responseOf, dev.pointsman.gateway.registry.GenerationScope scope) {
        TemperatureMode mode = temperaturePolicy.effectiveMode(temperatureOverride);
        Supplier<T> compute = () -> {
            T produced = provider.get();
            store(request, responseOf.apply(produced), tenantId, control, temperatureOverride, contextOverride, scope);
            return produced;
        };
        if (!singleFlightEnabled || !props.enabled() || control == CacheControl.NO_STORE
                || Boolean.TRUE.equals(request.logprobs())
                || ContentExtractor.hasMutableImage(request)   // G02: ineligible for every reuse, sharing included
                || !temperaturePolicy.coalesceEligibleForTemperature(mode, request.temperature())) {
            return new SingleFlight.Shared<>(compute.get(), false);
        }
        String key;
        try {
            key = compositeKey(request, tenantId, extractor.extract(request), scope);
        } catch (RuntimeException e) {
            return new SingleFlight.Shared<>(compute.get(), false);
        }
        SingleFlight.Shared<T> shared = singleFlight.share(key, compute);
        if (shared.coalesced() && !scope.publishable(responseOf.apply(shared.value()).model())) {
            // Campaign 75 (Review 74 F1 residual): the flight key carries the registry-wide generation digest, so a
            // follower only ever joins a leader admitted under the same configuration; but the leader may have been
            // SERVED by a model outside this follower's route whose setting is declared. Compatibility cannot be
            // established, so the shared result is rejected BEFORE it is treated as a coalesced delivery and the
            // follower executes its own call (its own bound attempt, accounting and settlement; its admission slot is
            // held throughout). Publication rejection never stands in for this check.
            metrics.counter("gateway.cache.share_refused", "reason", "generation_unbound").increment();
            return new SingleFlight.Shared<>(provider.get(), false);
        }
        if (shared.coalesced()) {
            // G03, the sharing half: execution sharing keys on the composite key, which omits
            // max_tokens on purpose (a ceiling, not identity). The read path guards that with the
            // finish-reason-aware servable check; the share path did not, so a follower asking for
            // at most 10 output tokens received the leader's 80-token answer. A follower whose cap
            // the leader's answer does not fit computes on its own behalf (without storing: the
            // leader's complete answer is the better entry). The allow-set half of the same rule
            // needs the caller's identity and lives in the controller (CacheReplayPolicy).
            if (!servableForMaxTokens(responseOf.apply(shared.value()), request.maxTokens())) {
                metrics.counter("gateway.cache.share_refused", "reason", "max_tokens").increment();
                return new SingleFlight.Shared<>(provider.get(), false);
            }
            metrics.counter("gateway.cache.coalesced").increment();
        }
        return shared;
    }

    // ── Invalidation (admin API) ────────────────────────────────────────────────

    /**
     * The scope used when a caller passes none (campaign 71 shape, kept for fixtures and non-request callers): the
     * requested model's own row, read ONCE per call from the live registry. The request path passes the scope computed
     * from its admitted snapshot instead (campaign 73). Absent (no registry bean) means no generation setting.
     */
    private volatile java.util.function.Function<String, dev.pointsman.gateway.registry.GenerationScope> liveScope = model -> dev.pointsman.gateway.registry.GenerationScope.NONE;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setModelRegistry(dev.pointsman.gateway.registry.ModelRegistry registry) {
        setLiveScope(model -> dev.pointsman.gateway.registry.GenerationScope.of(registry.snapshot(), java.util.List.of(model)));
    }

    private dev.pointsman.gateway.registry.GenerationScope scopeFor(ChatCompletionRequest request) {
        if (request.model() == null) {
            return dev.pointsman.gateway.registry.GenerationScope.NONE;
        }
        dev.pointsman.gateway.registry.GenerationScope g = liveScope.apply(request.model());
        return g == null ? dev.pointsman.gateway.registry.GenerationScope.NONE : g;
    }

    /** Test seam for the fallback resolver above. */
    void setLiveScope(java.util.function.Function<String, dev.pointsman.gateway.registry.GenerationScope> resolver) {
        this.liveScope = resolver == null ? model -> dev.pointsman.gateway.registry.GenerationScope.NONE : resolver;
    }

    /** The M-3 fan-out; absent without Redis, in which case there is one instance to invalidate. */
    private volatile CacheInvalidationPublisher invalidationFanOut;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setInvalidationFanOut(CacheInvalidationPublisher fanOut) {
        this.invalidationFanOut = fanOut;
    }

    /**
     * What a received invalidation does on THIS instance (M-3, {@link CacheInvalidationListener}):
     * drop the in-process tier. L1 is exact-keyed by an opaque hash, not tenant-filterable, so a
     * tenant message clears it wholesale exactly as the door does locally. The shared L2 is not
     * touched here: the publishing instance flushed it before publishing.
     */
    public void evictLocal(CacheInvalidationMessage message) {
        l1.clear();
        log.info("cache L1 dropped on invalidation from another instance: {}", message.wire());
    }

    /**
     * Flush the entire cache — L1 exact and all L2 vectors + response bodies, every tenant. Then the
     * other instances (M-3): this instance's L1 is cleared synchronously, the shared L2 is flushed,
     * and only then is the all-marker published, so no subscriber can drop its L1 and refill it from
     * an L2 that has not been flushed yet.
     */
    public void invalidateAll() {
        l1.clear();
        l2.invalidateAll();
        fanOut(CacheInvalidationMessage.all());
        log.info("cache invalidated: all tenants");
    }

    /**
     * Flush one tenant's L2 semantic entries. L1 is exact-keyed (opaque hash, not tenant-filterable),
     * so it is flushed wholesale — cheap and short-lived — to guarantee no stale exact hit survives.
     * The other instances drop their L1 the same way, after the shared L2 is flushed (M-3). The door
     * refused a glob before reaching here; the message refuses it again rather than trusting that.
     */
    public void invalidateTenant(String tenantId) {
        l1.clear();
        l2.invalidateTenant(tenantId);
        fanOut(CacheInvalidationMessage.tenant(tenantId));
        log.info("cache invalidated: tenant={}", tenantId);
    }

    private void fanOut(CacheInvalidationMessage message) {
        CacheInvalidationPublisher publisher = invalidationFanOut;
        if (publisher == null) {
            return;   // no Redis: one instance, already invalidated above
        }
        if (message.refused()) {
            log.warn("cache invalidation not fanned out: {}", message.reason());
            return;
        }
        publisher.publish(message);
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

    /**
     * Why (or that) the semantic tier runs for this request - ONE decision shared by the read
     * and the write, returned as the reason so the skip is disclosable ({@code X-Cache-Semantic},
     * the l2_skipped counter) instead of collapsing into an unexplained MISS.
     */
    private CacheResult.SemanticOutcome semanticEligibility(ChatCompletionRequest request,
                                                            List<ContentPart> parts, TemperatureMode mode) {
        if (hasTools(request)) {
            // T-2: A TOOL REQUEST NEVER TOUCHES THE SEMANTIC TIER, on read or on write.
            // L2 matches on embedded MESSAGE CONTENT, and two prompts can be near-identical while
            // offering completely different tools - so a similarity score says nothing about
            // whether the two callers offered the model the same options. "Semantically similar"
            // is simply not defined over tool sets, and inventing a definition for it inside a
            // cache lookup is the wrong place to make that ruling.
            //
            // L1 still serves these, and serves them well: an agent loop repeats the SAME tool set
            // on every turn, so the exact key hits constantly. Stated limitation, in the cache docs.
            metrics.counter("gateway.cache.l2_skipped", "reason", "tools").increment();
            return CacheResult.SemanticOutcome.SKIPPED_TOOLS;
        }
        if (!temperaturePolicy.semanticEligibleForTemperature(mode, request.temperature())) {
            return CacheResult.SemanticOutcome.SKIPPED_TEMPERATURE;
        }
        if (!meetsMinLength(parts)) {
            return CacheResult.SemanticOutcome.SKIPPED_SHORT;
        }
        if (!l2.consultable(parts)) {
            return CacheResult.SemanticOutcome.UNREADY;
        }
        if (!l2.fitsWindow(parts)) {
            // THE WINDOW GUARD (fix 2 of the 128-token bug): above the embedder's real window the
            // semantic tier is skipped entirely - matching a fragment against whole documents is
            // how a 30k-token document was served another's answer at cosine 1.0000. Counted here
            // (the "tools" precedent) and disclosed on the wire via the returned outcome.
            // MiniLM also refuses this optional check when its character/concurrency
            // resource bound is reached; window eligibility is then unproven.
            metrics.counter("gateway.cache.l2_skipped", "reason", "window").increment();
            return CacheResult.SemanticOutcome.SKIPPED_WINDOW;
        }
        return CacheResult.SemanticOutcome.CONSULTED;
    }

    private static boolean hasTools(ChatCompletionRequest request) {
        return request.tools() != null && !request.tools().isEmpty();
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
    /** PF-AO-1: the reason prefix of an answer whose serving identity the deployment did not accept. */
    static final String UNVERIFIED_IDENTITY = "native_model_";

    static boolean isCacheable(ChatCompletionResponse response) {
        if (response == null || response.choices() == null || response.choices().isEmpty()) {
            return false;
        }
        // PF-AO-1 (trust completion, 20 Oct 2026): an answer whose serving identity was unknown, mismatched or conflicting
        // is delivered to its own caller but never published under this route's key - a later hit would attribute it to
        // the deployment it may not have come from. (An answer whose usage alone was untrusted stays cacheable: its
        // identity is the route's, and a hit books ESTIMATED at zero cost as every hit does.)
        if (response.usage() != null && response.usage().unverified() != null
                && response.usage().unverified().startsWith(UNVERIFIED_IDENTITY)) {
            return false;
        }
        var first = response.choices().get(0);
        return first.message() != null
                && first.message().content() != null
                && !first.message().content().isBlank();
    }

    private String compositeKey(ChatCompletionRequest request, String tenantId, List<ContentPart> parts, dev.pointsman.gateway.registry.GenerationScope scope) {
        List<byte[]> prints = new ArrayList<>(parts.size());
        for (ContentPart part : parts) {
            Fingerprinter fp = fingerprinters.get(part.modality());
            if (fp == null) {
                throw new IllegalStateException("no fingerprinter for modality " + part.modality());
            }
            prints.add(fp.fingerprint(part));
        }
        // Fold temperature into the key (different sampling → different expected output). max_tokens is
        // deliberately NOT in the key — it's a ceiling, not part of the answer's identity — so a
        // complete cached answer can be reused across caps via the finish-reason-aware servability
        // check (see servableForMaxTokens). An ABSENT temperature is its own key value (ruling R4,
        // September 2026 review): the provider samples at its own default for it, so it is not
        // the deterministic 0.0 it used to be normalised to. contractScope() renders it the same way.
        // Campaign 75: the registry-wide generation identity (always present, namespace gen/v3) is part of every exact
        // key. Its separate trust digest also partitions every route on accepted-id policy changes, including fallback.
        // Entries predating trust enforcement are unreachable; old in-flight work stays in its pinned namespace.
        // The JSON request identity ends in ']', so the suffix cannot be forged by request content.
        String identity = CacheIdentity.request(request) + "#gen:" + scope.identity();
        return CacheKeys.composite(tenantId, props.version(), identity, prints);
    }

    /**
     * Whether a cached response may be served for a request with this {@code requestMaxTokens} cap.
     * {@code max_tokens} is a ceiling, so a <strong>complete</strong> answer (finish_reason != "length")
     * is reusable under any cap at least as large as the answer's length; a <strong>truncated</strong>
     * answer (finish_reason == "length") was cut at its own cap, so it's only reusable at that same cap.
     * Missing or estimated token counts cannot prove that an answer fits a cap. Capped requests
     * therefore miss in that case; a complete answer remains reusable only on a genuinely uncapped
     * legacy call. The HTTP controller also checks the gateway's implied cap for capless requests.
     */
    public static boolean servableForMaxTokens(ChatCompletionResponse cached, Integer requestMaxTokens) {
        boolean truncated = cached.choices() != null && !cached.choices().isEmpty()
                && "length".equals(cached.choices().get(0).finishReason());
        Integer completion = cached.usage() == null ? null : cached.usage().completionTokens();

        if (requestMaxTokens == null) {
            return !truncated;          // no cap → wants the full answer; never serve a truncated one
        }
        if (completion == null || Boolean.TRUE.equals(cached.usage().estimated())) {
            return false;              // an estimate cannot establish this caller's output ceiling
        }
        if (truncated) {
            return requestMaxTokens.intValue() == completion.intValue(); // same cap → same truncation
        }
        return requestMaxTokens >= completion;                          // complete → fits under the cap
    }

    /** Exact model string today; {@code family} mode (collapsing variants) is a future opt-in. */
    private String modelKey(ChatCompletionRequest request) {
        return request.model();
    }

    /**
     * The L2 <em>contract scope</em>: a hash over everything that defines the shape of a correct
     * answer but is NOT the question being paraphrased — version salt, model, {@code temperature},
     * the system/developer prompt, and the <em>prior conversation turns</em>. Folded into the L2
     * namespace so semantic matching only ever collapses paraphrases produced under an identical
     * contract <em>and</em> after an identical prior conversation. This realises the two-stage
     * "semantic recall + exact contract filter" pattern as a pre-filter partition (GPTCache scoped-key
     * / Portkey namespace style); see {@code docs/semantic-cache.md} §3.4.
     */
    /** The temperature as key text: the number when given, {@code absent} when not (R4). */
    static String temperatureKey(ChatCompletionRequest request) {
        return request.temperature() == null ? "absent" : String.valueOf(request.temperature());
    }

    private String contractScope(ChatCompletionRequest request, String contextScopeKey, dev.pointsman.gateway.registry.GenerationScope scope) {
        String temperature = temperatureKey(request);
        // max_tokens is intentionally absent here — it's enforced by the finish-reason-aware
        // servability check, not by partitioning the namespace (so larger-cap requests can reuse a
        // complete short answer). The context scope key (from ContextResolver) pins the prior
        // conversation per the active context mode — empty for last-turn / summarize / selective,
        // the exact or recent-window prior turns otherwise — so a follow-up turn can't collide with
        // an earlier one (multi-turn false positive).
        // The embedder fingerprint pins the embedding space: swapping/upgrading the embedder changes
        // the scope, so old (incompatible) vectors become unreachable instead of being matched against
        // new query vectors — the embedding-model-drift guard (audit A-10).
        String contract = CacheIdentity.encode("semantic-v2", props.version(), modelKey(request),
                temperature, request.serviceTier(), CacheIdentity.semanticHistory(request), contextScopeKey,
                extractor.conversationSuffix(request), extractor.imageIdentities(request),
                request.tools(), request.toolChoice(), request.parallelToolCalls(),
                dev.pointsman.gateway.api.RequestControls.cacheKey(request), l2.embedderFingerprint());
        // Campaign 75: the same always-present registry-wide generation identity partitions the semantic space.
        contract = contract + "#gen:" + scope.identity();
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
