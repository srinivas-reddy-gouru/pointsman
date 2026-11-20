package dev.pointsman.gateway.cache;

import dev.pointsman.gateway.identity.KeyKind;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.IdentityAdminService.KeySpec;
import dev.pointsman.gateway.identity.Organization;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * End-to-end cache wiring test: proves the {@link CacheService} integration in
 * {@code ChatCompletionsController} sets the {@code X-Cache} headers and short-circuits the
 * provider on a hit. The cache is enabled only for this class (the rest of the test suite
 * runs with {@code pointsman.cache.enabled=false}).
 *
 * <p>Each test uses a distinct prompt so the shared application-context cache cannot leak
 * results between methods.
 *
 * <p>Every request here carries an <em>identified</em> virtual key (see {@link #seedKey()}), so the
 * cache scope is the caller's stable org id. Anonymous traffic deliberately no longer shares a cache
 * (C-1: {@code CacheScopes.anonScope()} salts each anonymous request) — that behaviour has its own
 * end-to-end proof in {@link #anonymousRepeatsNeverShareTheCache()} and a unit proof in
 * {@code AnonCacheLeakRedFirstTest}. These hit/miss tests exercise the intact cache MECHANISM, which
 * is why they must be identified.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "pointsman.cache.enabled=true",
        // Pin the hermetic backends so this test never depends on a running Redis container or
        // downloads the MiniLM model, regardless of what the app's application.yml defaults to.
        "pointsman.cache.vector-backend=memory",
        "pointsman.cache.embedder=hashing",
        "pointsman.cache.min-prompt-chars=20",
        "pointsman.cache.modalities.text.enabled=true",
        "pointsman.cache.modalities.text.threshold=0.92"
})
class CacheIntegrationTest {

    @RegisterExtension
    static WireMockExtension openAiMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void overrideProviderBaseUrls(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url",    openAiMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", openAiMock::baseUrl);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate restTemplate;
    @Autowired IdentityAdminService admin;

    /** A stable identified caller — its org id is the cache scope every hit/miss test shares. */
    private String rawKey;

    @BeforeEach
    void seedKey() {
        String orgName = "Cache IT " + System.nanoTime();
        Organization org = admin.createOrganization(orgName, IdentityAdminService.LimitSpec.NONE);
        rawKey = admin.issueKey(new KeySpec(orgName, null, null, org.getId(), null, List.of(), null, KeyKind.SERVICE, null)).rawKey();
    }

    private static final String OPENAI_CHAT_RESPONSE = """
            {
              "id": "chatcmpl-wiremock",
              "object": "chat.completion",
              "created": 1700000000,
              "model": "gpt-4o-mini",
              "choices": [{
                "index": 0,
                "message": {"role": "assistant", "content": "A cached answer."},
                "finish_reason": "stop"
              }],
              "usage": {"prompt_tokens": 10, "completion_tokens": 4, "total_tokens": 14}
            }
            """;

    /** OpenAI SSE: role+content, " stream.", finish, usage, DONE. Usage proves a capped replay fits. */
    private static final String OPENAI_STREAM_RESPONSE =
            "data: {\"id\":\"chatcmpl-s1\",\"object\":\"chat.completion.chunk\",\"created\":1700000000,\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Cached\"},\"finish_reason\":null}]}\n\n"
          + "data: {\"id\":\"chatcmpl-s1\",\"object\":\"chat.completion.chunk\",\"created\":1700000000,\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\" stream.\"},\"finish_reason\":null}]}\n\n"
          + "data: {\"id\":\"chatcmpl-s1\",\"object\":\"chat.completion.chunk\",\"created\":1700000000,\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
          + "data: {\"id\":\"chatcmpl-s1\",\"object\":\"chat.completion.chunk\",\"created\":1700000000,\"model\":\"gpt-4o-mini\",\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":3,\"total_tokens\":13}}\n\n"
          + "data: [DONE]\n\n";

    private void stubOpenAi() {
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(OPENAI_CHAT_RESPONSE)));
    }

    private void stubOpenAiStream() {
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody(OPENAI_STREAM_RESPONSE)));
    }

    @Test
    void missThenL1HitOnIdenticalRepeat() {
        stubOpenAi();
        Object body = chat("Summarise the plot of Hamlet in three sentences");

        var miss = exchange(body, null).getHeaders();
        assertThat(miss.getFirst("X-Cache")).isEqualTo("MISS");
        // Always-on self-description (fix 2): a consulted miss SAYS it consulted, so a caller
        // can tell it from a skipped-for-length or disabled semantic tier without a probe.
        assertThat(miss.getFirst("X-Cache-Semantic")).isEqualTo("consulted");
        assertThat(exchange(body, null).getHeaders().getFirst("X-Cache")).isEqualTo("HIT-L1");
    }

    @Test
    void noCacheHeaderBypassesRead() {
        stubOpenAi();
        Object body = chat("List the planets of the solar system in order");

        assertThat(exchange(body, null).getHeaders().getFirst("X-Cache")).isEqualTo("MISS");
        // no-cache → ignore the cached entry, recompute (still MISS, not HIT).
        var bypassed = exchange(body, "no-cache").getHeaders();
        assertThat(bypassed.getFirst("X-Cache")).isEqualTo("MISS");
        assertThat(bypassed.getFirst("X-Cache-Semantic")).isEqualTo("bypassed");
    }

    @Test
    void paraphraseHitsL2WithSimilarityHeader() {
        stubOpenAi();
        assertThat(exchange(chat("What is the population of Tokyo?"), null)
                .getHeaders().getFirst("X-Cache")).isEqualTo("MISS");

        // Same tokens, different exact string (no '?') → L1 misses, L2 matches.
        ResponseEntity<Map> hit = exchange(chat("What is the population of Tokyo"), null);
        assertThat(hit.getHeaders().getFirst("X-Cache")).isEqualTo("HIT-L2");
        assertThat(hit.getHeaders().getFirst("X-Cache-Similarity")).isNotBlank();
    }

    @Test
    void streamingMissThenHitReplaysCachedAnswerAsSse() {
        stubOpenAiStream();
        Object body = streamChat("Explain how virtual threads work in Java 21");

        // 1st streaming request → MISS: forwarded from the provider in pieces, accumulated, stored.
        ResponseEntity<String> miss = streamExchange(body);
        assertThat(miss.getHeaders().getFirst("X-Cache")).isEqualTo("MISS");
        assertThat(miss.getBody()).contains("Cached").contains("stream.").contains("[DONE]"); // arrives chunked

        // 2nd identical streaming request → HIT: replayed from cache as proper chat.completion.chunk
        // events (NOT the raw chat.completion JSON). Single-chunk replay → the answer is contiguous.
        // Store is async, so retry until it lands.
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            ResponseEntity<String> hit = streamExchange(body);
            assertThat(hit.getHeaders().getFirst("X-Cache")).isEqualTo("HIT-L1");
            assertThat(hit.getBody())
                    .contains("chat.completion.chunk")   // re-shaped to streaming form
                    .contains("\"delta\"")               // delta-shaped, not "message"
                    .contains("Cached stream.")          // assembled answer, one content chunk
                    .contains("[DONE]");
        });
    }

    /**
     * C-1 at the wire: two ANONYMOUS requests with the identical prompt must BOTH miss — the per-request
     * salt in {@code CacheScopes.anonScope()} means anonymous traffic never shares a cached answer. The
     * counterpart to {@link #missThenL1HitOnIdenticalRepeat()} (which, being identified, DOES hit).
     */
    @Test
    void anonymousRepeatsNeverShareTheCache() {
        stubOpenAi();
        Object body = chat("Describe the water cycle in two sentences");

        assertThat(anonExchange(body).getHeaders().getFirst("X-Cache")).isEqualTo("MISS");
        // Same prompt, still anonymous → a fresh salt → still a MISS (no anon-to-anon sharing).
        assertThat(anonExchange(body).getHeaders().getFirst("X-Cache")).isEqualTo("MISS");
    }

    // ── helpers ──────────────────────────────────────────────────────────────────

    /** temperature 0 on purpose: since ruling R4 (September 2026 review) an ABSENT temperature is
     *  a sampled request and the default exact-only mode keeps it off the semantic tier; these
     *  scenes are about the tiers, so they ask deterministically. The absent case has its own pin. */
    private static Object chat(String userContent) {
        return Map.of(
                "model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", userContent)),
                "temperature", 0.0,
                "stream", false);
    }

    private static Object chatWithoutTemperature(String userContent) {
        return Map.of(
                "model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", userContent)),
                "stream", false);
    }

    @org.junit.jupiter.api.Test
    void anAbsentTemperatureIsSampledSoTheSemanticTierIsSkippedButTheExactRetryStillHits_R4() {
        stubOpenAi();
        Object body = chatWithoutTemperature("Summarise the plot of Hamlet in three sentences please");
        var miss = exchange(body, null).getHeaders();
        assertThat(miss.getFirst("X-Cache")).isEqualTo("MISS");
        assertThat(miss.getFirst("X-Cache-Semantic"))
                .as("absent temperature samples at the provider's default: not a deterministic request")
                .isEqualTo("skipped-temperature");
        assertThat(exchange(body, null).getHeaders().getFirst("X-Cache"))
                .as("the byte-identical retry still hits the exact tier").isEqualTo("HIT-L1");
        openAiMock.verify(1, postRequestedFor(urlEqualTo("/v1/chat/completions")));
    }

    private static Object streamChat(String userContent) {
        return Map.of(
                "model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", userContent)),
                "temperature", 0.0,   // R4: deterministic on purpose, see chat()
                "stream", true);
    }

    private ResponseEntity<String> streamExchange(Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.TEXT_EVENT_STREAM));
        headers.setBearerAuth(rawKey);
        ResponseEntity<String> resp = restTemplate.postForEntity(
                "http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers),
                String.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        return resp;
    }

    @SuppressWarnings("unchecked")
    private ResponseEntity<Map> exchange(Object body, String cacheControl) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(rawKey);
        if (cacheControl != null) {
            headers.set("X-Cache-Control", cacheControl);
        }
        ResponseEntity<Map> resp = restTemplate.postForEntity(
                "http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers),
                Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        return resp;
    }

    /** Same call as {@link #exchange}, but keyless — a genuinely anonymous request. */
    @SuppressWarnings("unchecked")
    private ResponseEntity<Map> anonExchange(Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<Map> resp = restTemplate.postForEntity(
                "http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers),
                Map.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        return resp;
    }
}
