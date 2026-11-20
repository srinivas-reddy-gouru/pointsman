package dev.pointsman.gateway.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The streaming error contract: a mid-stream provider failure delivers one final in-band
 * {@code data: {"error": {message, type, param, code}}} event and completes the stream normally —
 * never a bare connection close (which SDKs surface as "connection dropped" instead of a typed
 * error). {@code [DONE]} means success: an errored stream must not send it, a successful stream
 * must send it and no error event.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class StreamingErrorEventTest {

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

    /** Two well-formed chunks, then a line that fails chunk deserialisation mid-stream. */
    private static final String BROKEN_MID_STREAM =
            "data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
            + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Hel\"},\"finish_reason\":null}]}\n\n"
            + "data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
            + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"lo\"},\"finish_reason\":null}]}\n\n"
            + "data: nope\n\n";

    private static final String CLEAN_STREAM =
            "data: {\"id\":\"s2\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
            + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Hi!\"},\"finish_reason\":\"stop\"}]}\n\n"
            + "data: [DONE]\n\n";

    /** The redacted-key fragment a real provider 401 body carries — must never reach the stream. */
    private static final String LEAK_MARKER = "sk-proj-****WXYZ";

    private static final String UPSTREAM_401_BODY =
            "{\"error\": {\"message\": \"Incorrect API key provided: " + LEAK_MARKER
            + ".\", \"type\": \"invalid_request_error\", \"param\": null, \"code\": \"invalid_api_key\"}}";

    @RegisterExtension
    static WireMockExtension openAiMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void overrideProviderBaseUrls(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url",    openAiMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", openAiMock::baseUrl);
        registry.add("spring.ai.ollama.base-url",    openAiMock::baseUrl);
    }

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate restTemplate;

    @Autowired
    io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry circuitBreakers;

    @Autowired
    dev.pointsman.gateway.routing.CooldownCache cooldownCache;

    private final ObjectMapper json = new ObjectMapper();

    /**
     * Resilience state is SHARED SINGLETON state within this class's Spring context, and these tests
     * deliberately make providers fail — {@code upstream401…} fails EVERY ladder rung on purpose. Those
     * failures feed the circuit breakers (a 5xx/4xx pattern trips the breaker; {@code cooldownsProvider()}
     * covers only 429s, so cooldowns are belt-and-braces here). Left unreset, an opened breaker outlives
     * the method that opened it — {@code wait-duration-in-open-state} is 10s — and the NEXT method in this
     * class exhausts the ladder and sees {@code all_allowed_models_unavailable} instead of its own stub.
     *
     * <p>This is the established idiom (LadderIntegrationTest, TraceTruthTest, GoldenMetricsTest,
     * ObservabilityO1SpanTest, ProviderSpanSemConvTest, …); this class was an omission from it. Pinned by
     * {@link ResilienceStateIsolationTest}.
     *
     * <p><b>NOT the fix for this class's rare full-estate flake (KI-1).</b> That flake is NOT
     * breaker-caused: every test class gets its OWN CircuitBreakerRegistry (proven by an identity
     * experiment — 8 classes, 8 distinct identity hashes), so nothing can leak IN from a predecessor;
     * and this class runs green standalone, which refutes leakage from WITHIN. This reset is
     * convention-consistency and defence-in-depth against a real-but-separate hazard. The open issue,
     * with the full elimination history, is {@code docs/known-issues.md} → KI-1.
     */
    @org.junit.jupiter.api.BeforeEach
    void resetSharedResilienceState() {
        circuitBreakers.getAllCircuitBreakers()
                .forEach(io.github.resilience4j.circuitbreaker.CircuitBreaker::reset);
        cooldownCache.clearAll();
    }

    @Test
    void midStreamFailureDeliversAnInBandErrorEventAndNoDone() throws Exception {
        openAiMock.resetAll();
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "text/event-stream")
                .withBody(BROKEN_MID_STREAM)));

        String body = stream("A prompt that will break mid-stream, deterministically.");

        // At least one good chunk precedes the error (the second may race the error signal inside
        // a single TCP burst — the contract is chunks-then-error, not an exact count).
        assertThat(body).contains("Hel");
        assertThat(body.indexOf("Hel")).isLessThan(body.indexOf("\"error\""));
        JsonNode error = extractErrorEvent(body);
        assertThat(error.path("type").asText()).isEqualTo("provider_error");
        assertThat(error.has("param")).isTrue();                  // four-field shape, in-band too
        assertThat(error.has("code")).isTrue();
        assertThat(body).doesNotContain("[DONE]");                // [DONE] means success — this wasn't
    }

    /** v1 qualification gate 4 (Q04.14, 25 September 2026): two well-formed chunks, then the body simply ENDS - no
     *  finish_reason, no [DONE]: what a dropped provider connection looks like to the gateway. */
    private static final String TRUNCATED_STREAM =
            "data: {\"id\":\"s3\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
            + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Partial \"},\"finish_reason\":null}]}\n\n"
            + "data: {\"id\":\"s3\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
            + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"answer\"},\"finish_reason\":null}]}\n\n";

    @Test
    void aStreamThatEndsWithoutFinishingDeliversAnInBandErrorEventAndNoDone() throws Exception {
        openAiMock.resetAll();
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "text/event-stream")
                .withBody(TRUNCATED_STREAM)));

        String body = stream("A stream whose provider stops without finishing.");

        assertThat(body).contains("Partial ").contains("answer");
        JsonNode error = extractErrorEvent(body);
        assertThat(error.path("code").asText()).isEqualTo("upstream_stream_truncated");
        assertThat(error.path("type").asText()).isEqualTo("provider_error");
        assertThat(body).as("[DONE] means success; a truncated answer must not claim it").doesNotContain("[DONE]");
    }

    @Test
    void upstream401OnAStreamRequestEmitsTheSanitizedProviderAuthEvent() throws Exception {
        repeatPolicyRouter.setRepeatPolicy(dev.pointsman.gateway.routing.RepeatPolicy.EVIDENCE_ONLY);   // production policy
        openAiMock.resetAll();
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(401)
                .withHeader("Content-Type", "application/json")
                .withBody(UPSTREAM_401_BODY)));

        String body = stream("A stream request that the provider rejects with 401.");

        JsonNode error = extractErrorEvent(body);
        // Successor of gb3: the provider received the stream request and rejected the gateway's credential; that answer is
        // the caller's, sent nothing again - the event carries the provider's auth error again (as before slice ②), still
        // sanitized, still no [DONE].
        assertThat(error.path("code").asText()).isEqualTo("provider_auth_misconfigured");
        assertThat(error.path("type").asText()).isEqualTo("provider_error");
        assertThat(body)
                .doesNotContain(LEAK_MARKER)                      // commit-1 sanitization applies in-band
                .doesNotContain("Incorrect API key")
                .doesNotContain("[DONE]");
    }

    @Test
    void aSuccessfulStreamEndsWithDoneAndCarriesNoErrorEvent() {
        openAiMock.resetAll();
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "text/event-stream")
                .withBody(CLEAN_STREAM)));

        String body = stream("A prompt that streams to a clean completion.");

        assertThat(body).contains("[DONE]");
        assertThat(body).doesNotContain("\"error\"");
    }

    /** POSTs a streaming request and returns the full SSE body (the emitter completes → body closes). */
    private String stream(String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<String, Object> body = Map.of(
                "model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", content)),
                "stream", true);
        ResponseEntity<String> res = restTemplate.exchange(
                "http://localhost:" + port + "/v1/chat/completions",
                HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
        return res.getBody() == null ? "" : res.getBody();
    }

    /** Finds and parses the single in-band {@code data: {"error": ...}} event in an SSE body. */
    private JsonNode extractErrorEvent(String sseBody) throws Exception {
        for (String line : sseBody.split("\n")) {
            if (line.startsWith("data:") && line.contains("\"error\"")) {
                return json.readTree(line.substring("data:".length()).trim()).path("error");
            }
        }
        throw new AssertionError("no in-band error event found in SSE body:\n" + sseBody);
    }
}
