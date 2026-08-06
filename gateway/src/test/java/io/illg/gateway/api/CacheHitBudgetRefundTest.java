package io.illg.gateway.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.cache.CacheResult;
import io.illg.gateway.cache.CacheService;
import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.identity.IdentityResolver;
import io.illg.gateway.tenancy.UsageEventRepository;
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
        registry.add("illg.redis.enabled", () -> "true");
        registry.add("illg.redis.cache.host", REDIS::getHost);
        registry.add("illg.redis.cache.port", () -> REDIS.getMappedPort(6379));
        registry.add("illg.redis.counter.host", REDIS::getHost);
        registry.add("illg.redis.counter.port", () -> REDIS.getMappedPort(6379));
        registry.add("illg.ratelimit.budget.price-per-1k-tokens", () -> "1.0");   // $1 / 1k tokens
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

    @org.springframework.beans.factory.annotation.Autowired
    io.illg.gateway.core.store.LimitRuleRepository ruleRepo;
    @org.springframework.beans.factory.annotation.Autowired
    io.illg.gateway.core.store.LimitRuleSnapshot ruleSnapshot;

    @Test
    void cacheHitDrawsNoBudget() throws Exception {
        IdentityBundle bundle = io.illg.gateway.identity.TestBundles.bundle(KEY_ID, true, null, null, null, IdentityBundle.Limits.NONE /* the budget lives as a seeded RULE now */, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, List.of());
        when(identityResolver.resolve(anyString())).thenReturn(Optional.of(bundle));
        // SEEDED SINCE THE COLUMNS RETIRED: a cost rule speaks for the mocked key, so the
        // refund keeps the request under a limit that is genuinely enforced.
        ruleRepo.save(io.illg.gateway.core.store.LimitRuleEntity.fromDomain(new io.illg.gateway.core.limit.LimitRule(
                io.illg.gateway.core.store.Derivation.limitRuleId("key", "budget", KEY_ID),
                io.illg.gateway.core.store.Derivation.rootScopeId(),
                java.util.Map.of(io.illg.gateway.core.limit.LimitAttribute.CREDENTIAL, KEY_ID.toString()),
                List.of(io.illg.gateway.core.limit.LimitAttribute.CREDENTIAL),
                io.illg.gateway.core.limit.LimitAmount.COST, new BigDecimal("0.25"),
                new io.illg.gateway.core.limit.LimitWindow(
                        io.illg.gateway.core.limit.LimitWindow.Kind.CALENDAR, 1,
                        io.illg.gateway.core.limit.LimitWindow.Unit.DAY,
                        new io.illg.gateway.core.limit.CalendarAnchor(
                                java.time.ZoneId.of("UTC"), java.time.LocalTime.MIDNIGHT, null)),
                io.illg.gateway.core.limit.LimitAction.BLOCK,
                io.illg.gateway.core.limit.LimitAttribute.SCOPE, null)));
        ruleSnapshot.reload();

        // Force every lookup to hit with a $0.10-worth response — no provider is called on this path.
        ChatCompletionResponse cached = objectMapper.readValue(CACHED_RESPONSE, ChatCompletionResponse.class);
        when(cacheService.lookup(any(), any(), any(), any(), any())).thenReturn(CacheResult.l1(cached));

        // Four sync hits against a $0.25 cap. A hit is served before the ladder's per-attempt reserve, so it
        // charges nothing and the counter never climbs — all admit. Were a hit to reserve like a miss, two
        // $0.10 charges would 402 the third.
        for (int i = 1; i <= 4; i++) {
            ResponseEntity<String> r = chat(false);
            assertThat(r.getStatusCode()).as("request " + i + " (cache hit) admitted").isEqualTo(HttpStatus.OK);
            assertThat(r.getHeaders().getFirst("X-Cache")).isEqualTo("HIT-L1");
        }

        // The STREAMING-replay exit (cached response replayed as SSE) takes the same pre-ladder cache path —
        // no reserve, no charge (it never reaches the per-attempt gate). Two streaming hits must also admit.
        for (int i = 5; i <= 6; i++) {
            ResponseEntity<String> r = chat(true);
            assertThat(r.getStatusCode()).as("request " + i + " (streaming cache hit) admitted").isEqualTo(HttpStatus.OK);
            assertThat(r.getHeaders().getFirst("X-Cache")).isEqualTo("HIT-L1");
        }

        // The ledger holds only zero-cost rows — a hit incurs no spend, on the counter and in the ledger alike.
        awaitApiKeySpendSettled();
        assertThat(usageEvents.sumCostByApiKeyIdSince(KEY_ID, Instant.EPOCH)).isEqualByComparingTo(BigDecimal.ZERO);
    }

    private ResponseEntity<String> chat(boolean streaming) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(io.illg.gateway.identity.TestTokens.token("cache-key"));
        String body = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],"
                + "\"max_tokens\":50,\"stream\":" + streaming + "}";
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
}
