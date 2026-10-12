package dev.pointsman.gateway.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.cache.CacheResult;
import dev.pointsman.gateway.cache.CacheService;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.IdentityResolver;
import dev.pointsman.gateway.tenancy.UsageEventRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * A <b>cache hit draws no budget</b> — and under S4 it does so <b>structurally</b>. The per-attempt budget
 * reserve now lives INSIDE the routing ladder, and a cache hit is served BEFORE the ladder is ever reached,
 * so a hit never reserves and never charges. This locks that in: the live Redis counter and the durable
 * ledger row both stay at zero for a hit, so they never diverge (the ledger records 0 for a hit; the
 * counter is never touched).
 *
 * <p>The semantic cache is a no-op in the {@code test} profile (no embedding model), so the hit is forced by
 * stubbing {@link CacheService#lookup}. Every request is then a hit: with a ${@code 0.25} cap and each real
 * response worth $0.10, six requests — four sync and two <b>streaming</b> (the SSE-replay exit takes the
 * same pre-ladder cache path) — all admit because a hit never reserves; were a hit to reserve like a miss,
 * the third would 402.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@Testcontainers
class CacheHitBudgetRefundTest {

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    private static final UUID KEY_ID = UUID.fromString("55555555-5555-5555-5555-555555555555");

    private static final String CACHED_RESPONSE = """
            {"id":"c1","object":"chat.completion","created":1700000000,"model":"gpt-4o-mini",
             "choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":40,"completion_tokens":60,"total_tokens":100}}""";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("pointsman.redis.enabled", () -> "true");
        registry.add("pointsman.redis.cache.host", REDIS::getHost);
        registry.add("pointsman.redis.cache.port", () -> REDIS.getMappedPort(6379));
        registry.add("pointsman.redis.counter.host", REDIS::getHost);
        registry.add("pointsman.redis.counter.port", () -> REDIS.getMappedPort(6379));
        registry.add("pointsman.ratelimit.budget.price-per-1k-tokens", () -> "1.0");   // $1 / 1k tokens
    }

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @Autowired
    ObjectMapper objectMapper;

    @Autowired
    UsageEventRepository usageEvents;

    @MockBean
    IdentityResolver identityResolver;

    @MockBean
    CacheService cacheService;

    @org.springframework.test.context.bean.override.mockito.MockitoSpyBean
    dev.pointsman.gateway.guardrail.GuardrailService guardrailService;

    @org.springframework.beans.factory.annotation.Autowired
    dev.pointsman.gateway.core.store.LimitRuleRepository ruleRepo;
    @org.springframework.beans.factory.annotation.Autowired
    dev.pointsman.gateway.core.store.LimitRuleSnapshot ruleSnapshot;

    @Test
    void cacheHitDrawsNoBudget() throws Exception {
        IdentityBundle bundle = dev.pointsman.gateway.identity.TestBundles.bundle(KEY_ID, true, null, null, null, IdentityBundle.Limits.NONE /* the budget lives as a seeded RULE now */, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, List.of());
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(bundle));
        // SEEDED SINCE THE COLUMNS RETIRED: a cost rule speaks for the mocked key, so the
        // refund keeps the request under a limit that is genuinely enforced.
        ruleRepo.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(new dev.pointsman.gateway.core.limit.LimitRule(
                dev.pointsman.gateway.core.store.Derivation.limitRuleId("key", "budget", KEY_ID),
                dev.pointsman.gateway.core.store.Derivation.rootScopeId(),
                java.util.Map.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL, KEY_ID.toString()),
                List.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL),
                dev.pointsman.gateway.core.limit.LimitAmount.COST, new BigDecimal("0.25"),
                new dev.pointsman.gateway.core.limit.LimitWindow(
                        dev.pointsman.gateway.core.limit.LimitWindow.Kind.CALENDAR, 1,
                        dev.pointsman.gateway.core.limit.LimitWindow.Unit.DAY,
                        new dev.pointsman.gateway.core.limit.CalendarAnchor(
                                java.time.ZoneId.of("UTC"), java.time.LocalTime.MIDNIGHT, null)),
                dev.pointsman.gateway.core.limit.LimitAction.BLOCK,
                dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE, null)));
        ruleSnapshot.reload();

        // Force every lookup to hit with a $0.10-worth response — no provider is called on this path.
        ChatCompletionResponse cached = objectMapper.readValue(CACHED_RESPONSE, ChatCompletionResponse.class);
        when(cacheService.lookup(any(), any(), any(), any(), any(), any())).thenReturn(CacheResult.l2(dev.pointsman.gateway.cache.Modality.TEXT, 1.0, cached));

        // Four sync hits against a $0.25 cap. A hit is served before the ladder's per-attempt reserve, so it
        // charges nothing and the counter never climbs — all admit. Were a hit to reserve like a miss, two
        // $0.10 charges would 402 the third.
        for (int i = 1; i <= 4; i++) {
            ResponseEntity<String> r = chat(false);
            assertThat(r.getStatusCode()).as("request " + i + " (cache hit) admitted").isEqualTo(HttpStatus.OK);
            assertThat(r.getHeaders().getFirst("X-Cache")).isEqualTo("HIT-L2");
        }

        // The STREAMING-replay exit (cached response replayed as SSE) takes the same pre-ladder cache path —
        // no reserve, no charge (it never reaches the per-attempt gate). Two streaming hits must also admit.
        for (int i = 5; i <= 6; i++) {
            ResponseEntity<String> r = chat(true);
            assertThat(r.getStatusCode()).as("request " + i + " (streaming cache hit) admitted").isEqualTo(HttpStatus.OK);
            assertThat(r.getHeaders().getFirst("X-Cache")).isEqualTo("HIT-L2");
        }

        org.mockito.Mockito.verify(cacheService, org.mockito.Mockito.times(6))
                .promoteReplay(any(), anyString(), any(), any(), any(), any());

        // The ledger holds only zero-cost rows — a hit incurs no spend, on the counter and in the ledger alike.
        awaitApiKeySpendSettled();
        assertThat(usageEvents.sumCostByApiKeyIdSince(KEY_ID, Instant.EPOCH)).isEqualByComparingTo(BigDecimal.ZERO);
    }

    private ResponseEntity<String> chat(boolean streaming) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(dev.pointsman.gateway.identity.TestTokens.token("cache-key"));
        String body = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                + "\"max_tokens\":100,\"stream\":" + streaming + "}";
        return rest.exchange("http://localhost:" + port + "/v1/chat/completions",
                HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    /** Wait for the six async hit-rows to land (all zero-cost) before asserting the ledger total. */
    private void awaitApiKeySpendSettled() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline && usageEvents.count() < 6) {
            Thread.sleep(50);
        }
    }

    // ---- September 2026 review, G01: a hit is replayed only to a caller allowed its model ----

    private static final String CACHED_BY_A_FALLBACK = """
            {"id":"c2","object":"chat.completion","created":1700000000,"model":"gpt-4o",
             "choices":[{"index":0,"message":{"role":"assistant","content":"served by the fallback"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":40,"completion_tokens":60,"total_tokens":100}}""";

    /**
     * The fallback-served variant of G01 at the controller seam: a request for gpt-4o-mini was once
     * served by the ladder's fallback gpt-4o and cached under gpt-4o-mini's key with gpt-4o in the
     * body. A key allowed ONLY gpt-4o-mini now asks the same question: the exact tier answers, and
     * before this slice the controller replayed gpt-4o's completion to a caller who may not use
     * gpt-4o. Now the hit is refused as a MISS, disclosed on X-Cache-Semantic, and the request
     * routes (the routing seam is mocked to throw, which is enough to prove it was reached and the
     * cached body was not served).
     */
    @Test
    void aHitServedByAModelOutsideTheCallersAllowSetIsRefusedAndRouted() throws Exception {
        IdentityBundle bundle = dev.pointsman.gateway.identity.TestBundles.bundle(KEY_ID, true, null, null, null,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                IdentityBundle.Limits.NONE, List.of("gpt-4o-mini"));
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(bundle));
        ChatCompletionResponse cached = objectMapper.readValue(CACHED_BY_A_FALLBACK, ChatCompletionResponse.class);
        when(cacheService.lookup(any(), any(), any(), any(), any(), any())).thenReturn(CacheResult.l1(cached));
        when(cacheService.computeWithSingleFlight(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("routed instead of replayed"));

        ResponseEntity<String> r = chat(false);
        assertThat(r.getStatusCode().is2xxSuccessful()).as("the cached gpt-4o answer was NOT served").isFalse();
        assertThat(r.getBody()).doesNotContain("served by the fallback");
        assertThat(r.getHeaders().getFirst("X-Cache")).as("a refused replay is a miss").isEqualTo("MISS");
        assertThat(r.getHeaders().getFirst("X-Cache-Semantic")).isEqualTo("replay-refused");
        org.mockito.Mockito.verify(cacheService).computeWithSingleFlight(any(), any(), any(), any(), any(), any(), any(), any());
        org.mockito.Mockito.verify(cacheService, org.mockito.Mockito.never())
                .promoteReplay(any(), anyString(), any(), any(), any(), any());
    }

    @Test
    void outputGuardrailRefusalCannotPromoteSyncOrStreamingReplay() throws Exception {
        IdentityBundle bundle = dev.pointsman.gateway.identity.TestBundles.bundle(KEY_ID, true, null, null, null,
                IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                IdentityBundle.Limits.NONE, List.of("gpt-4o-mini"));
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(bundle));
        var cached = objectMapper.readValue(CACHED_RESPONSE, ChatCompletionResponse.class);
        when(cacheService.lookup(any(), any(), any(), any(), any(), any()))
                .thenReturn(CacheResult.l2(dev.pointsman.gateway.cache.Modality.TEXT, 1.0, cached));
        org.mockito.Mockito.doThrow(new dev.pointsman.gateway.guardrail.GuardrailViolationException(
                "test-output", "refuse cached output"))
                .when(guardrailService).applyOutput(any(), any(), anyString(), any(), any(), any());
        for (boolean streaming : new boolean[]{false, true}) {
            var response = chat(streaming);
            assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(response.getBody()).contains("guardrail_violation");
        }
        org.mockito.Mockito.verify(cacheService, org.mockito.Mockito.never())
                .promoteReplay(any(), anyString(), any(), any(), any(), any());
    }

    // ---- M-7: the anti-poisoning bound is fleet-wide ------------------------------------

    @org.springframework.beans.factory.annotation.Autowired
    dev.pointsman.gateway.ratelimit.RateLimitStrategyRegistry limitStrategies;

    /**
     * Multi-instance slice C, finding M-7. The feedback limiter's javadoc calls its default the
     * anti-poisoning floor, "so raising it is a deliberate operator act" - and running ten
     * instances raised it tenfold with no act at all, because the window was a per-JVM Caffeine
     * cache. The pairing with M-2 was perverse: a legitimate rating had a 1/N chance of being
     * counted while an attacker spraying the fleet got N times the budget.
     *
     * <p>Two controllers over ONE Redis are two instances. Five ratings spread across both must
     * exhaust the budget for that key, and the sixth must be refused whichever instance takes it.
     * Per-JVM, each would have allowed five of its own.
     */
    @Test
    void theFeedbackLimitIsSharedAcrossInstances() {
        var instanceA = new FeedbackController(java.util.Optional.empty(), limitStrategies,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), 5, 60);
        var instanceB = new FeedbackController(java.util.Optional.empty(), limitStrategies,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), 5, 60);
        UUID sprayer = UUID.randomUUID();

        assertThat(instanceA.tryAcquire(sprayer)).isTrue();
        assertThat(instanceB.tryAcquire(sprayer)).isTrue();
        assertThat(instanceA.tryAcquire(sprayer)).isTrue();
        assertThat(instanceB.tryAcquire(sprayer)).isTrue();
        assertThat(instanceA.tryAcquire(sprayer)).isTrue();

        assertThat(instanceB.tryAcquire(sprayer))
                .as("the sixth rating for this key, on either instance, is over the shared budget")
                .isFalse();
        assertThat(instanceA.tryAcquire(sprayer)).isFalse();

        // a different key is untouched: the bound is per key, not global
        assertThat(instanceA.tryAcquire(UUID.randomUUID())).isTrue();
    }
}
