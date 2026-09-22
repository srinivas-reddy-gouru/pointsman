package dev.pointsman.gateway.cache;

import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.cache.content.ContentExtractor;
import dev.pointsman.gateway.cache.fingerprint.TextFingerprinter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.mock.env.MockEnvironment;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The L2 latency armor — the properties that make the semantic cache an accelerator that can never
 * become a brake:
 * <ol>
 *   <li><b>Breaker:</b> consecutive L2 failures OPEN the circuit and L2 is skipped entirely —
 *       lookups stop touching Redis at all (miss, ~zero cost) instead of paying an op-timeout each.</li>
 *   <li><b>Async store:</b> the response path returns immediately even when the L2 write blocks;
 *       a full queue DROPS the write (counted) rather than slowing anything.</li>
 * </ol>
 * Deterministic: the SemanticCache is a stub; no Redis, no clocks.
 */
class CacheL2ArmorTest {

    private static final String LONG_PROMPT =
            "What is the capital of France, and why is it Paris specifically?";

    private final SemanticCache l2 = mock(SemanticCache.class);
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();

    private CacheService service(int storeQueue) {
        // The fix-2 eligibility consults the real SemanticCache for readiness and window fit;
        // this fixture's l2 is a mock, so both must say "go" for the armor paths to be reached.
        when(l2.consultable(any())).thenReturn(true);
        when(l2.fitsWindow(any())).thenReturn(true);
        CacheProperties props = new CacheProperties(true, "exact", "v1", 20, false,
                new CacheProperties.L1(10_000, 15),
                new CacheProperties.L2(24, 0.85),
                Map.of("text", new CacheProperties.ModalityConfig(true, 0.92, "hashing-text-v1", false)),
                Map.of());
        MockEnvironment env = new MockEnvironment();
        when(l2.embedderFingerprint()).thenReturn("text:hashing-text-v1:384");
        return new CacheService(props, new ContentExtractor(), List.of(new TextFingerprinter()),
                new ExactMatchCache(props, true), l2, new SingleFlight(60_000),
                new TemperatureCachePolicy(env, props),
                new ContextResolver(new ContentExtractor(), new ContextCachePolicy(env),
                        new CacheContextClient(new dev.pointsman.gateway.config.PolicyServiceEndpoint("http://localhost:0"), 50), metrics),
                metrics, CacheHitSampler.disabled(),
                CircuitBreakerRegistry.ofDefaults(),
                dev.pointsman.gateway.observability.GatewayTracing.disabled(), true, storeQueue);
    }

    @Test
    void malformedSearchReplyFailsOpenAndIncrementsTheLookupErrorCounter() {
        CacheService svc = service(100);
        when(l2.lookup(any(), anyString(), anyString(), any(Duration.class)))
                .thenThrow(new io.lettuce.core.RedisException("Malformed FT.SEARCH reply: expected map"));
        CacheResult result = svc.lookup(req(LONG_PROMPT), "_anon", CacheService.CacheControl.DEFAULT);
        assertThat(result.hit()).isFalse();
        assertThat(result.semantic()).isEqualTo(CacheResult.SemanticOutcome.ERROR);
        assertThat(metrics.counter("gateway.cache.errors", "stage", "lookup").count()).isEqualTo(1);
    }

    @Test
    void consecutiveL2FailuresOpenTheBreakerAndStopTouchingRedis() {
        CacheService svc = service(100);
        AtomicInteger l2Calls = new AtomicInteger();
        when(l2.lookup(any(), anyString(), anyString(), any(Duration.class)))
                .thenAnswer(inv -> {
                    l2Calls.incrementAndGet();
                    throw new io.lettuce.core.RedisCommandExecutionException("search command failed");
                });

        for (int i = 0; i < 40; i++) {
            // Every failure fails open to a miss; after the window fills, the breaker OPENS.
            int before = l2Calls.get();
            CacheResult result = svc.lookup(req("prompt variant " + i), "_anon",
                    CacheService.CacheControl.DEFAULT);
            assertThat(result.hit()).isFalse();
            // A breaker skip must not claim that embedding/index lookup happened. The load
            // harness uses this header to prove that its MISS arm actually exercises L2.
            if (l2Calls.get() == before) {
                assertThat(result.semantic()).isEqualTo(CacheResult.SemanticOutcome.SKIPPED_CIRCUIT_OPEN);
                assertThat(result.semantic().token()).isEqualTo("skipped-circuit-open");
            } else {
                assertThat(result.semantic()).isEqualTo(CacheResult.SemanticOutcome.ERROR);
            }
        }

        int reached = l2Calls.get();
        assertThat(metrics.counter("gateway.cache.errors", "stage", "lookup").count())
                .isEqualTo(reached);                             // errors are not healthy misses
        assertThat(reached).isLessThan(40);                       // the breaker cut Redis off
        assertThat(metrics.counter("gateway.cache.l2.skipped", "op", "lookup").count())
                .isEqualTo(40 - reached);                         // the rest were zero-cost skips
    }

    @Test
    void theResponsePathNeverWaitsForTheL2Store() throws Exception {
        CacheService svc = service(100);
        CountDownLatch storeBlocked = new CountDownLatch(1);
        Mockito.doAnswer(inv -> {
            storeBlocked.await(10, TimeUnit.SECONDS);             // a wedged Redis write
            return null;
        }).when(l2).store(any(), anyString(), anyString(), any(Duration.class), any(), anyString());

        long start = System.nanoTime();
        svc.store(req(LONG_PROMPT), resp("Paris."), "_anon", CacheService.CacheControl.DEFAULT);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(elapsedMs).isLessThan(1_000L);                 // returned immediately, write pending
        storeBlocked.countDown();
    }

    @Test
    void aFullStoreQueueDropsTheWriteAndCountsIt() throws Exception {
        CacheService svc = service(1);                            // writer + queue of exactly one
        CountDownLatch storeBlocked = new CountDownLatch(1);
        Mockito.doAnswer(inv -> {
            storeBlocked.await(10, TimeUnit.SECONDS);
            return null;
        }).when(l2).store(any(), anyString(), anyString(), any(Duration.class), any(), anyString());

        svc.store(req(LONG_PROMPT + " one"), resp("A."), "_anon", CacheService.CacheControl.DEFAULT);   // occupies the writer
        svc.store(req(LONG_PROMPT + " two"), resp("B."), "_anon", CacheService.CacheControl.DEFAULT);   // fills the queue
        svc.store(req(LONG_PROMPT + " three"), resp("C."), "_anon", CacheService.CacheControl.DEFAULT); // DROPPED

        assertThat(metrics.counter("gateway.cache.store.dropped").count()).isEqualTo(1.0);
        storeBlocked.countDown();
    }

    /** 15 September four-hour soak: the Redis tier grew without bound. A closed write admission skips the write, counts
     *  why, and never reaches the semantic cache. */
    @Test
    void aClosedWriteAdmissionSkipsTheL2WriteAndCountsIt() {
        CacheService svc = service(100);
        L2WriteAdmission admission = mock(L2WriteAdmission.class);
        when(admission.admitsWrite()).thenReturn(false);
        when(admission.reason()).thenReturn("full");
        svc.setL2WriteAdmission(admission);

        svc.store(req(LONG_PROMPT), resp("Paris."), "_anon", CacheService.CacheControl.DEFAULT);
        svc.awaitStores();

        Mockito.verify(l2, Mockito.never()).store(any(), anyString(), anyString(), any(Duration.class), any(), anyString());
        assertThat(metrics.counter("gateway.cache.store.skipped", "reason", "full").count()).isEqualTo(1.0);
    }

    /** Review of the stores smoke: admission was checked only before queueing, so a write queued while the guard was
     *  open still landed after it closed. The writer rechecks when the write runs. */
    @Test
    void aWriteQueuedBeforeTheGuardClosedIsSkippedWhenItRuns() throws Exception {
        CacheService svc = service(100);
        java.util.concurrent.atomic.AtomicBoolean open = new java.util.concurrent.atomic.AtomicBoolean(true);
        L2WriteAdmission admission = mock(L2WriteAdmission.class);
        when(admission.admitsWrite()).thenAnswer(inv -> open.get());
        when(admission.reason()).thenReturn("full");
        svc.setL2WriteAdmission(admission);
        CountDownLatch writerBusy = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger writes = new AtomicInteger();
        Mockito.doAnswer(inv -> {
            writes.incrementAndGet();
            writerBusy.countDown();
            release.await(10, TimeUnit.SECONDS);
            return null;
        }).when(l2).store(any(), anyString(), anyString(), any(Duration.class), any(), anyString());

        svc.store(req(LONG_PROMPT + " first"), resp("A."), "_anon", CacheService.CacheControl.DEFAULT);
        assertThat(writerBusy.await(5, TimeUnit.SECONDS)).as("the first write is in progress").isTrue();
        svc.store(req(LONG_PROMPT + " second"), resp("B."), "_anon", CacheService.CacheControl.DEFAULT);   // queued while open
        open.set(false);                                                                                   // the guard closes
        release.countDown();
        svc.awaitStores();

        assertThat(writes.get()).as("the queued write did not land after the guard closed").isEqualTo(1);
        assertThat(metrics.counter("gateway.cache.store.skipped", "reason", "full").count()).isEqualTo(1.0);
    }

    /** temperature 0 on purpose (ruling R4, September 2026 review): an ABSENT temperature is a
     *  sampled request that the default exact-only mode keeps off the semantic tier, and these
     *  scenes are about the semantic tier's armour. Until this slice the null read as 0.0. */
    private static ChatCompletionRequest req(String content) {
        return new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", content)), null, 0.0, null);
    }

    private static ChatCompletionResponse resp(String content) {
        return new ChatCompletionResponse("id", "chat.completion", 1L, "gpt-4o-mini",
                List.of(new ChatChoice(0, new ChatMessage("assistant", content), "stop")), null);
    }
}
