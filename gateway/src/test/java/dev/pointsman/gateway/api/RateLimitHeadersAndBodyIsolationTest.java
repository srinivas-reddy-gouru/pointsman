package dev.pointsman.gateway.api;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.IdentityResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.RegisterExtension;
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

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * The two LiteLLM regressions this slice inoculates against, both on the new (flag-on) rate-limit path:
 * <ul>
 *   <li><b>Direction OUT (#27748)</b> — {@code X-RateLimit-Remaining-*} must reach the client on <em>every</em>
 *       path (sync, streaming, 429), set synchronously before the response commits. A sync-only test would
 *       pass while streaming silently drops them (exactly how LiteLLM shipped it).</li>
 *   <li><b>Direction IN (#28146)</b> — no rate-limit / identity state may leak into the outbound provider
 *       body, on the primary <em>and</em> the failover provider (LiteLLM's leak only showed on the
 *       non-primary path, hidden because lenient providers ignore unknown params).</li>
 * </ul>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        // Review finding 8.1: this class runs with the STREAMING CACHE OFF. No pin here depends on
        // the cache (the test profile keeps the cache off anyway), and the flag used to switch
        // off BILLING for every stream along with it - the accounting pin below must hold without
        // the cache tee. It lives in this class rather than its own because a new @SpringBootTest
        // configuration is one more context in the estate's single fork, which runs at the edge
        // of its heap (the surefire.extraJvmArgs note in the pom); this context already has
        // Redis, a tokens rule per key and streamed requests, which is everything the scene needs.
        properties = "pointsman.cache.streaming.enabled=false")
@ActiveProfiles("test")
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)   // the fallback test trips OpenAI's breaker → run it LAST
class RateLimitHeadersAndBodyIsolationTest {

    // Successor of gb3: production sends nothing again after a provider's error answer (RepeatPolicy.EVIDENCE_ONLY, pinned
    // in AmbiguousSendRuleTest and the rewritten contract tests). This class uses error answers to make the ladder hop and
    // examines what a hop does, so it installs the permissive test policy and restores production after every test.
    @org.springframework.beans.factory.annotation.Autowired
    dev.pointsman.gateway.routing.ModelRouter repeatPolicyRouter;

    @org.junit.jupiter.api.BeforeEach
    void permitRepeatsForLadderMechanics() {
        repeatPolicyRouter.setRepeatPolicy(dev.pointsman.gateway.testsupport.RepeatPolicies.PERMIT_ALL);
    }

    @org.junit.jupiter.api.AfterEach
    void restoreProductionRepeatPolicy() {
        repeatPolicyRouter.setRepeatPolicy(dev.pointsman.gateway.routing.RepeatPolicy.EVIDENCE_ONLY);
    }

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @RegisterExtension
    static WireMockExtension openAiMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    private static final String OPENAI_CHAT_RESPONSE = """
            {"id":"c1","object":"chat.completion","model":"gpt-4o-mini",
             "choices":[{"index":0,"message":{"role":"assistant","content":"hi"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":10,"completion_tokens":9,"total_tokens":19}}""";

    private static final String OPENAI_STREAM_RESPONSE =
            "data: {\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
            + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"hi\"},\"finish_reason\":\"stop\"}]}\n\n"
            + "data: [DONE]\n\n";

    /** A stream whose final chunk carries the provider's usage: assembles to 6/4/10. */
    private static final String OPENAI_USAGE_STREAM_RESPONSE =
            "data: {\"id\":\"u1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
            + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"str\"},\"finish_reason\":null}]}\n\n"
            + "data: {\"id\":\"u1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
            + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"eamed\"},\"finish_reason\":\"stop\"}],"
            + "\"usage\":{\"prompt_tokens\":6,\"completion_tokens\":4,\"total_tokens\":10}}\n\n"
            + "data: [DONE]\n\n";

    private static final String ANTHROPIC_CHAT_RESPONSE = """
            {"id":"msg_1","type":"message","role":"assistant",
             "content":[{"type":"text","text":"fallback"}],"model":"claude-haiku-4-5",
             "stop_reason":"end_turn","usage":{"input_tokens":10,"output_tokens":9}}""";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("pointsman.redis.enabled", () -> "true");
        registry.add("pointsman.redis.cache.host", REDIS::getHost);
        registry.add("pointsman.redis.cache.port", () -> REDIS.getMappedPort(6379));
        registry.add("pointsman.redis.counter.host", REDIS::getHost);
        registry.add("pointsman.redis.counter.port", () -> REDIS.getMappedPort(6379));
        registry.add("pointsman.ratelimit.rpm-window-millis", () -> "86400000");   // no refill during the test
        registry.add("pointsman.ratelimit.tpm-window-millis", () -> "86400000");
        registry.add("spring.ai.openai.base-url", openAiMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", openAiMock::baseUrl);
    }

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @MockBean
    IdentityResolver identityResolver;

    @Autowired
    dev.pointsman.gateway.core.store.LimitRuleRepository ruleRepo;
    @Autowired
    dev.pointsman.gateway.core.store.LimitRuleSnapshot ruleSnapshot;
    @Autowired
    dev.pointsman.gateway.tenancy.UsageEventRepository usageEvents;

    @BeforeEach
    void setUp() {
        // Each Bearer token → a distinct keyId → an independent rpm=3 / tpm=10000 counter, so the test
        // methods don't share rate-limit state (no Redis flush, no test-side Redis connection churn).
        // SEEDED SINCE THE COLUMNS RETIRED: the mocked identity remains the isolation fixture, and a
        // RULE speaks for each mocked key - root-scoped, credential-pinned, the projection's own shape
        // for a key's limits - so these pins assert the real (and only) enforcement mechanism.
        when(identityResolver.resolve(anyString())).thenAnswer(inv -> {
            UUID keyId = UUID.nameUUIDFromBytes(((String) inv.getArgument(0)).getBytes());
            return Optional.of(dev.pointsman.gateway.identity.TestBundles.bundle(keyId, true, null, null, null, new IdentityBundle.Limits(null), IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, List.of()));
        });
        for (String bearer : List.of("sync-decrement", "stream-headers", "in-primary", "in-fallback", "one-counter",
                "cache-off-ledger")) {
            // V35: the wire carries TestTokens.token(name), so the seeded keyId maps the TOKEN
            seedKeyRules(UUID.nameUUIDFromBytes(dev.pointsman.gateway.identity.TestTokens.token(bearer).getBytes()));
        }
        ruleSnapshot.reload();

        openAiMock.resetAll();
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody(OPENAI_CHAT_RESPONSE)));
    }

    /**
     * Review finding 8.1. With {@code pointsman.cache.streaming.enabled=false} (this class's setting)
     * the controller built no accumulator, so a streamed request assembled nothing: the reservation
     * was refunded in full and no ledger row was written - every stream free and invisible. The flag
     * gates the cache tee only now. Both halves of the accounting tee are pinned: the ledger row
     * carries the PROVIDER's tokens, and the tokens counter keeps the real usage - read as the
     * difference between two identical requests' {@code X-RateLimit-Remaining-Tokens}. The tpm
     * bucket refills over the frozen day window (10000 a day is 0.12 a second), so one token of
     * slack covers the gap between the two requests. Red first: no row, and the second header
     * read exactly the first.
     */
    @Test
    @Order(-1)   // before the breaker-tripping fallback test (@Order(4)); its own key, its own counters
    void withTheStreamingCacheOffAStreamStillLedgersAndKeepsItsRealTokens() {
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "text/event-stream")
                .withBody(OPENAI_USAGE_STREAM_RESPONSE)));
        usageEvents.deleteAll();

        ResponseEntity<String> first = postChat("cache-off-ledger", true);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(first.getBody()).contains("[DONE]");
        assertThat(first.getHeaders().getFirst("X-Cache"))
                .as("with the flag off a live stream consults no cache").isNull();
        long afterFirstReserve = Long.parseLong(first.getHeaders().getFirst("X-RateLimit-Remaining-Tokens"));

        // THE LEDGER HALF - and the row is written in doFinally AFTER the counter reconcile, so
        // its presence also means the reconcile has run before the second request reserves.
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                .untilAsserted(() -> assertThat(usageEvents.count()).isEqualTo(1));
        var row = usageEvents.findAll().get(0);
        assertThat(row.getPromptTokens()).as("the provider's prompt tokens, not an estimate").isEqualTo(6);
        assertThat(row.getCompletionTokens()).isEqualTo(4);
        assertThat(row.isCacheHit()).isFalse();

        // THE COUNTER HALF: the first stream's ten real tokens stay on the bucket.
        ResponseEntity<String> second = postChat("cache-off-ledger", true);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        long afterSecondReserve = Long.parseLong(second.getHeaders().getFirst("X-RateLimit-Remaining-Tokens"));
        assertThat(afterSecondReserve)
                .as("the first stream's real usage stays on the tokens counter (was: fully refunded)")
                .isBetween(afterFirstReserve - 10, afterFirstReserve - 10 + 1);
    }

    // ── Direction OUT — headers reach the client on every path ──────────────────────────────────────

    @Test
    @Order(1)
    void remainingRequestsHeaderDecrementsAcrossSyncRequestsAndAppearsOnThe429() {
        for (int expectedRemaining : new int[]{2, 1, 0}) {
            ResponseEntity<String> ok = postChat("sync-decrement", false);
            assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(ok.getHeaders().getFirst("X-RateLimit-Remaining-Requests"))
                    .isEqualTo(String.valueOf(expectedRemaining));
            assertThat(ok.getHeaders().getFirst("X-RateLimit-Remaining-Tokens")).isNotNull();   // TPM present too
        }

        ResponseEntity<String> denied = postChat("sync-decrement", false);
        assertThat(denied.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(denied.getHeaders().getFirst("X-RateLimit-Remaining-Requests")).isEqualTo("0");   // boundary reads 0
        assertThat(denied.getHeaders().getFirst("X-RateLimit-Dimension")).isEqualTo("rpm");
        assertThat(denied.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNotNull();   // bare Retry-After
    }

    @Test
    @Order(2)
    void remainingHeadersAlsoAppearOnTheStreamingPath() {
        // The path-specific bug: LiteLLM lost these on streaming (headers already committed). A fresh key →
        // first streaming request → remaining 2, and the header MUST be present on the streaming response.
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "text/event-stream").withBody(OPENAI_STREAM_RESPONSE)));

        ResponseEntity<String> streamed = postChat("stream-headers", true);

        assertThat(streamed.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(streamed.getHeaders().getFirst("X-RateLimit-Remaining-Requests")).isEqualTo("2");
        assertThat(streamed.getHeaders().getFirst("X-RateLimit-Remaining-Tokens")).isNotNull();
    }

    // ── Direction IN — no rate-limit state leaks into the outbound provider body ─────────────────────

    @Test
    @Order(3)
    void noRateLimitStateLeaksIntoTheOutboundBodyOnThePrimaryPath() {
        postChat("in-primary", false);

        List<LoggedRequest> sent = openAiMock.findAll(postRequestedFor(anyUrl()));
        assertThat(sent).isNotEmpty();
        sent.forEach(this::assertOutboundBodyIsClean);
    }

    @Test
    @Order(4)
    void noRateLimitStateLeaksIntoTheOutboundBodyOnTheFallbackPath() {
        // Primary OpenAI fails → Anthropic failover succeeds. LiteLLM's leak only showed on the non-primary
        // provider, so the failover body must be proven clean too.
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(429).withHeader("Content-Type", "application/json")
                .withBody("{\"error\":{\"message\":\"rate limited\",\"type\":\"tokens\"}}")));
        openAiMock.stubFor(post(urlEqualTo("/v1/messages")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody(ANTHROPIC_CHAT_RESPONSE)));

        ResponseEntity<String> r = postChat("in-fallback", false);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);   // served by the Anthropic fallback

        List<LoggedRequest> sent = openAiMock.findAll(postRequestedFor(anyUrl()));
        assertThat(sent).hasSizeGreaterThanOrEqualTo(2);   // the failed primary AND the fallback
        sent.forEach(this::assertOutboundBodyIsClean);      // every outbound body is clean, primary + failover
    }

    /** Asserts the outbound provider body carries only spec fields — no rate-limit / identity leakage. */
    private void assertOutboundBodyIsClean(LoggedRequest request) {
        String body = request.getBodyAsString();
        assertThat(body).as("outbound body to %s must be valid JSON with spec fields", request.getUrl())
                .contains("\"model\"").contains("\"messages\"");
        // Any of these substrings in the outbound body means rate-limit/identity state leaked (LiteLLM #28146).
        for (String forbidden : List.of("_litellm", "rate_limit", "ratelimit", "remaining", "acquisition",
                "reservation", "reserved", "descriptor", "bundle", "identity", "keyhash", "scope=", "concurrency")) {
            assertThat(body.toLowerCase()).as("outbound body must not leak '%s'", forbidden)
                    .doesNotContain(forbidden);
        }
    }

    /**
     * A LIMIT MEANS WHAT IT SAYS: rpm=3 admits three requests for this key - across models AND
     * across request types combined - and refuses the fourth. Under the retired
     * {@code (scope, model, request_type)} keying each (model, type) pair had its OWN counter,
     * so this exact sequence sailed through at 3 per pair and the configured number was off by
     * a factor nobody could see. The mutation that restores any per-request partition to the
     * key turns the fourth response 200 and reddens this loudly.
     */
    @Test
    @Order(0)   // BEFORE the breaker-tripping fallback test (@Order(4)) - a tripped OpenAI breaker 503s this
    void aLimitCountsAllModelsAndRequestTypesCombined() {
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody(OPENAI_CHAT_RESPONSE)));

        assertThat(postChat("one-counter-a", "gpt-4o-mini", false).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(postChat("one-counter-b", "gpt-4o", false).getStatusCode())
                .as("a DIFFERENT model draws from the SAME counter").isEqualTo(HttpStatus.OK);
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "text/event-stream").withBody(OPENAI_STREAM_RESPONSE)));
        assertThat(postChat("one-counter-c", "gpt-4o-mini", true).getStatusCode())
                .as("a STREAMING request draws from the SAME counter").isEqualTo(HttpStatus.OK);

        ResponseEntity<String> fourth = postChat("one-counter-d", "gpt-4o", false);
        assertThat(fourth.getStatusCode())
                .as("the configured 3 is the enforced 3 - all models and types combined")
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(fourth.getHeaders().getFirst("X-RateLimit-Dimension")).isEqualTo("rpm");
    }

    /** The one-counter pin's requests share ONE bearer (one key) while varying model and stream. */
    private ResponseEntity<String> postChat(String content, String model, boolean stream) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(dev.pointsman.gateway.identity.TestTokens.token("one-counter"));   // SAME key for all four → same rpm=3 counter
        String body = "{\"model\":\"" + model + "\",\"messages\":[{\"role\":\"user\",\"content\":\"" + content + "\"}],"
                + "\"stream\":" + stream + "}";
        return rest.exchange("http://localhost:" + port + "/v1/chat/completions",
                HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    /** The rules that speak for one mocked key: rpm 3 + tpm 10000, credential-pinned at the root. */
    private void seedKeyRules(UUID keyId) {
        var rolling = new dev.pointsman.gateway.core.limit.LimitWindow(
                dev.pointsman.gateway.core.limit.LimitWindow.Kind.ROLLING, 1,
                dev.pointsman.gateway.core.limit.LimitWindow.Unit.MINUTE, null);
        ruleRepo.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(new dev.pointsman.gateway.core.limit.LimitRule(
                UUID.nameUUIDFromBytes(("hdr-rpm-" + keyId).getBytes()),
                dev.pointsman.gateway.core.store.Derivation.rootScopeId(),
                java.util.Map.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL, keyId.toString()),
                List.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL),
                dev.pointsman.gateway.core.limit.LimitAmount.REQUESTS, new java.math.BigDecimal(3), rolling,
                dev.pointsman.gateway.core.limit.LimitAction.BLOCK,
                dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE, null)));
        ruleRepo.save(dev.pointsman.gateway.core.store.LimitRuleEntity.fromDomain(new dev.pointsman.gateway.core.limit.LimitRule(
                UUID.nameUUIDFromBytes(("hdr-tpm-" + keyId).getBytes()),
                dev.pointsman.gateway.core.store.Derivation.rootScopeId(),
                java.util.Map.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL, keyId.toString()),
                List.of(dev.pointsman.gateway.core.limit.LimitAttribute.CREDENTIAL),
                dev.pointsman.gateway.core.limit.LimitAmount.TOKENS, new java.math.BigDecimal(10_000), rolling,
                dev.pointsman.gateway.core.limit.LimitAction.BLOCK,
                dev.pointsman.gateway.core.limit.LimitAttribute.SCOPE, null)));
    }

    private ResponseEntity<String> postChat(String content, boolean stream) {
        // Unique content per test → a cache MISS → the request actually reaches the provider (the IN tests
        // need the outbound call). Rate-limit admit runs before the cache, so repeated identical content
        // within a test still decrements the quota on cache hits.
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(dev.pointsman.gateway.identity.TestTokens.token(content));   // unique Bearer per test → unique keyId → independent counter
        String body = "{\"model\":\"gpt-4o-mini\",\"messages\":[{\"role\":\"user\",\"content\":\"" + content + "\"}],"
                + "\"stream\":" + stream + "}";
        return rest.exchange("http://localhost:" + port + "/v1/chat/completions",
                HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }
}
