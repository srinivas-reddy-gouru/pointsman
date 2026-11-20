package dev.pointsman.gateway.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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

import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.moreThanOrExactly;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Whose-fault discrimination for authentication failures — the upstream-401 misattribution contract:
 *
 * <ul>
 *   <li><b>Client credential fails at the gateway</b> → 401 {@code authentication_error} (the auth
 *       filter's verdict — unchanged).</li>
 *   <li><b>Provider rejects the GATEWAY'S credential</b> (upstream 401) → client-facing <b>502</b>
 *       {@code provider_error}, with <em>no fragment</em> of the upstream body (provider 401 bodies
 *       embed a redacted fragment of the failing operator key).</li>
 *   <li><b>The fallback chain advances</b> past an upstream 401 — each provider authenticates with
 *       its own credential — and even all-providers-401 surfaces as 502, never 401.</li>
 * </ul>
 *
 * WireMock stands in for all three providers; no network, no real keys.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class UpstreamAuthContractTest {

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

    /** The redacted-key fragment a real OpenAI 401 body carries — must never reach a client. */
    private static final String LEAK_MARKER = "sk-proj-****WXYZ";

    private static final String UPSTREAM_401_BODY = """
            {"error": {"message": "Incorrect API key provided: %s. You can find your API key at \
            https://platform.openai.com/account/api-keys.", "type": "invalid_request_error", \
            "param": null, "code": "invalid_api_key"}}""".formatted(LEAK_MARKER);

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void overrideProviderBaseUrls(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url",    providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
        registry.add("spring.ai.ollama.base-url",    providerMock::baseUrl);
    }

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate restTemplate;

    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void stubEveryProviderRejectingTheGatewayCredential() {
        providerMock.resetAll();
        providerMock.stubFor(post(anyUrl()).willReturn(aResponse()
                .withStatus(401)
                .withHeader("Content-Type", "application/json")
                .withBody(UPSTREAM_401_BODY)));
    }

    // (a) — client-side failure: the auth filter's 401 verdict is untouched by the remap
    @Test
    void aPresentButInvalidVirtualKeyIsStill401AuthenticationError() {
        HttpHeaders headers = jsonHeaders();
        headers.set(HttpHeaders.AUTHORIZATION, "Bearer sk-pointsman-definitely-not-a-real-key");

        ResponseEntity<String> res = postChat(headers, "Testing the client-side auth verdict here.");

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(res.getBody()).contains("authentication_error");
        providerMock.verify(0, postRequestedFor(anyUrl()));   // rejected before any provider call
        // Errors are exactly where a caller needs an id to quote — the filter's 401 carries it.
        assertThat(res.getHeaders().getFirst("X-Request-ID")).isNotBlank();
    }

    // (b) — upstream 401s on EVERY provider: slice ②'s structured 503 (exhaustion), and the
    // upstream body never leaks through. (Pre-S9 this surfaced the last provider's 502
    // provider_auth_misconfigured — the exhaustion re-shape is CHANGELOG'd.)
    /** Successor of gb3 (owner decision, 13 Nov 2026): the provider received the request and rejected the gateway's
     *  credential. Production surfaces that mapped error (502 provider_error, provider_auth_misconfigured, sanitized) and
     *  sends nothing again; before, the ladder walked every provider and answered the exhaustion 503. */
    @Test
    void anUpstream401SurfacesAs502ProviderErrorWithNoUpstreamFragment() throws Exception {
        repeatPolicyRouter.setRepeatPolicy(dev.pointsman.gateway.routing.RepeatPolicy.EVIDENCE_ONLY);   // production policy
        ResponseEntity<String> res = postChat(jsonHeaders(), "Testing the upstream credential rejection path.");

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        JsonNode error = json.readTree(res.getBody()).path("error");
        assertThat(error.path("type").asText()).isEqualTo("provider_error");
        assertThat(error.path("code").asText()).isEqualTo("provider_auth_misconfigured");
        assertThat(error.has("param")).isTrue();          // four-field shape: present…
        assertThat(error.get("param").isNull()).isTrue(); // …but null when inapplicable
        assertThat(res.getBody())
                .doesNotContain(LEAK_MARKER)
                .doesNotContain("Incorrect API key")
                .doesNotContain("platform.openai.com");
        // Exception-handler errors carry the correlation id too — and a caller-supplied id echoes.
        assertThat(res.getHeaders().getFirst("X-Request-ID")).isNotBlank();

        HttpHeaders withId = jsonHeaders();
        withId.set("X-Request-ID", "req-caller-supplied-42");
        ResponseEntity<String> echoed = postChat(withId, "Testing the caller-supplied id echo path.");
        assertThat(echoed.getHeaders().getFirst("X-Request-ID")).isEqualTo("req-caller-supplied-42");
    }

    /** Successor of gb3: one upstream 401 is the request's answer - the other providers are never asked. Under the
     *  permissive test policy the ladder still walks every provider and ends in the exhaustion 503 (kept below). */
    @Test
    void anUpstream401IsNotSentToTheOtherProviders() {
        repeatPolicyRouter.setRepeatPolicy(dev.pointsman.gateway.routing.RepeatPolicy.EVIDENCE_ONLY);   // production policy
        ResponseEntity<String> res = postChat(jsonHeaders(), "Testing that nothing is sent again after a 401.");

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        providerMock.verify(1, postRequestedFor(urlPathEqualTo("/v1/chat/completions"))); // openai, once
        providerMock.verify(0, postRequestedFor(urlPathEqualTo("/v1/messages")));          // anthropic, never
        providerMock.verify(0, postRequestedFor(urlPathEqualTo("/api/chat")));             // ollama, never
    }

    // Ladder mechanics under the permissive test policy: the walk advances past each 401 and exhausts as the 503.
    @Test
    void theFallbackChainAdvancesPastUpstream401AndAllProviders401IsStill502() {
        ResponseEntity<String> res = postChat(jsonHeaders(), "Testing that the fallback chain advances.");

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        providerMock.verify(moreThanOrExactly(1), postRequestedFor(urlPathEqualTo("/v1/chat/completions"))); // openai
        providerMock.verify(moreThanOrExactly(1), postRequestedFor(urlPathEqualTo("/v1/messages")));          // anthropic
        providerMock.verify(moreThanOrExactly(1), postRequestedFor(urlPathEqualTo("/api/chat")));             // ollama
    }

    @org.springframework.beans.factory.annotation.Autowired
    io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry circuitBreakers;
    @org.springframework.beans.factory.annotation.Autowired
    dev.pointsman.gateway.routing.CooldownCache cooldownCache;

    /** Slice ②: the ladder WRITES cooldowns on 401s too (UpstreamServerError → cooldown+advance,
     *  REQ-S9-04) — reset per test so each scenario walks a fresh ladder. */
    @org.junit.jupiter.api.BeforeEach
    void resetProviderHealthState() {
        circuitBreakers.getAllCircuitBreakers().forEach(
                io.github.resilience4j.circuitbreaker.CircuitBreaker::reset);
        cooldownCache.clearAll();
    }

    // ── Phase B, slice B2: every physical send carries its own dispatch id, on every code-backed adapter ──

    /** The dispatch id each provider request WireMock received carried, for one path. */
    private List<String> dispatchIdsReceived(String path) {
        return providerMock.findAll(postRequestedFor(urlPathEqualTo(path))).stream()
                .map(r -> r.getHeader("X-Pointsman-Dispatch-Id"))
                .toList();
    }

    private static void assertAllDistinctUuids(List<String> ids) {
        assertThat(ids).doesNotContainNull().doesNotHaveDuplicates();
        ids.forEach(id -> assertThat(java.util.UUID.fromString(id).toString()).isEqualTo(id));
    }

    @Test
    void everySyncSendAcrossTheLadderCarriesItsOwnDispatchId() {
        postChat(jsonHeaders(), "Testing the dispatch id on a synchronous ladder walk.");

        List<String> all = new java.util.ArrayList<>();
        for (String path : List.of("/v1/chat/completions", "/v1/messages", "/api/chat")) {   // openai, anthropic, ollama
            List<String> ids = dispatchIdsReceived(path);
            assertThat(ids).as("the %s adapter's sends carry the header", path).isNotEmpty();
            all.addAll(ids);
        }
        assertAllDistinctUuids(all);
    }

    @Test
    void everyStreamingSendAcrossTheLadderCarriesItsOwnDispatchId() {
        Map<String, Object> body = Map.of(
                "model", "gpt-4o-mini", "stream", true,
                "messages", List.of(Map.of("role", "user", "content", "Testing the dispatch id on a streamed ladder walk.")));
        restTemplate.exchange("http://localhost:" + port + "/v1/chat/completions",
                HttpMethod.POST, new HttpEntity<>(body, jsonHeaders()), String.class);

        List<String> all = new java.util.ArrayList<>();
        for (String path : List.of("/v1/chat/completions", "/v1/messages", "/api/chat")) {
            List<String> ids = dispatchIdsReceived(path);
            assertThat(ids).as("the %s adapter's streamed sends carry the header", path).isNotEmpty();
            all.addAll(ids);
        }
        assertAllDistinctUuids(all);
    }

    private ResponseEntity<String> postChat(HttpHeaders headers, String content) {
        Map<String, Object> body = Map.of(
                "model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", content)));
        return restTemplate.exchange("http://localhost:" + port + "/v1/chat/completions",
                HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private static HttpHeaders jsonHeaders() {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        return h;
    }
}
