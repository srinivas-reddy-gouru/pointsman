package dev.pointsman.gateway.api;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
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

import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration tests for POST /v1/chat/completions.
 *
 * <p>WireMock replaces the real OpenAI API so tests are deterministic and require no
 * network access or API key. Spring AI's {@code base-url} is overridden via
 * {@link DynamicPropertySource} to point to the WireMock server.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class ChatCompletionsControllerTest {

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

    // ── WireMock — stands in for api.openai.com ────────────────────────────────

    @RegisterExtension
    static WireMockExtension openAiMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void overrideProviderBaseUrls(DynamicPropertyRegistry registry) {
        // Spring AI appends /v1/chat/completions to these URLs
        registry.add("spring.ai.openai.base-url",    openAiMock::baseUrl);
        // Anthropic bean is created by autoconfigure; point it to WireMock so
        // context startup succeeds even though these tests don't call Claude models.
        registry.add("spring.ai.anthropic.base-url", openAiMock::baseUrl);
    }

    // ── Spring fixtures ────────────────────────────────────────────────────────

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate restTemplate;

    @Autowired
    io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry circuitBreakers;

    @Autowired
    dev.pointsman.gateway.routing.CooldownCache cooldownCache;

    /**
     * CACHE-OFF-SLICE FIND (a real one): the 429/500 fallback tests in this class trip the
     * OpenAI circuit breaker and put providers on 429-cooldown. Two sibling tests
     * (nonStreamingReturnsOpenAiShape, claudeTypoModelFallsBack...) were passing ONLY because
     * the then-silently-on cache served their identical "Hello" prompts from L1 — masking that
     * the real path was 503-ing on the tripped breaker + cooldown. With the test profile now
     * cache-off, every test here exercises the REAL path; this reset makes each test
     * deterministic regardless of sibling order.
     */
    @org.junit.jupiter.api.BeforeEach
    void resetProviderHealthState() {
        circuitBreakers.getAllCircuitBreakers().forEach(
                io.github.resilience4j.circuitbreaker.CircuitBreaker::reset);
        cooldownCache.clearAll();
    }

    // ── Canned OpenAI responses ────────────────────────────────────────────────

    private static final String OPENAI_CHAT_RESPONSE = """
            {
              "id": "chatcmpl-wiremock",
              "object": "chat.completion",
              "created": 1700000000,
              "model": "gpt-4o-mini",
              "choices": [{
                "index": 0,
                "message": {"role": "assistant", "content": "Hello! How can I help you today?"},
                "finish_reason": "stop"
              }],
              "usage": {
                "prompt_tokens": 10,
                "completion_tokens": 9,
                "total_tokens": 19
              }
            }
            """;

    /**
     * OpenAI SSE stream: two content tokens then DONE.
     * Each data: line is a JSON chunk; the blank line separates events (SSE spec).
     */
    /**
     * OpenAI 429 error response body — triggers RateLimitException in the pipeline.
     */
    private static final String OPENAI_429_RESPONSE = """
            {
              "error": {
                "message": "Rate limit reached for model gpt-4o-mini",
                "type": "tokens",
                "param": null,
                "code": "rate_limit_exceeded"
              }
            }
            """;

    /**
     * Anthropic 404 error response body — model not found.
     * Triggers ModelNotFoundException → intra-provider fallback in ModelRouter.
     */
    private static final String ANTHROPIC_404_RESPONSE = """
            {
              "type": "error",
              "error": {
                "type": "not_found_error",
                "message": "model: claude-haiku-4-5-6"
              }
            }
            """;

    /**
     * OpenAI 500 error response body — triggers BadGatewayException in the pipeline.
     */
    private static final String OPENAI_500_RESPONSE = """
            {
              "error": {
                "message": "The server had an error while processing your request.",
                "type": "server_error",
                "param": null,
                "code": null
              }
            }
            """;

    /**
     * Anthropic success response body for {@code POST /v1/messages}.
     * Used to verify the fallback chain: OpenAI fails → Anthropic succeeds → client gets 200.
     */
    private static final String ANTHROPIC_CHAT_RESPONSE = """
            {
              "id": "msg_wiremock",
              "type": "message",
              "role": "assistant",
              "content": [{"type": "text", "text": "Hello from Anthropic fallback!"}],
              "model": "claude-haiku-4-5",
              "stop_reason": "end_turn",
              "stop_sequence": null,
              "usage": {"input_tokens": 10, "output_tokens": 6}
            }
            """;

    private static final String OPENAI_STREAM_RESPONSE =
            "data: {\"id\":\"chatcmpl-s1\",\"object\":\"chat.completion.chunk\"," +
            "\"created\":1700000000,\"model\":\"gpt-4o-mini\"," +
            "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Hello\"}," +
            "\"finish_reason\":null}]}\n\n" +

            "data: {\"id\":\"chatcmpl-s1\",\"object\":\"chat.completion.chunk\"," +
            "\"created\":1700000000,\"model\":\"gpt-4o-mini\"," +
            "\"choices\":[{\"index\":0,\"delta\":{\"content\":\" world\"}," +
            "\"finish_reason\":null}]}\n\n" +

            "data: {\"id\":\"chatcmpl-s1\",\"object\":\"chat.completion.chunk\"," +
            "\"created\":1700000000,\"model\":\"gpt-4o-mini\"," +
            "\"choices\":[{\"index\":0,\"delta\":{}," +
            "\"finish_reason\":\"stop\"}]}\n\n" +

            "data: [DONE]\n\n";

    // ── Tests ──────────────────────────────────────────────────────────────────

    /** The plain 200 stub the blank-flow tests use (cheapest eligible = gpt-4o-mini → openai). */
    private void stubOpenAiSuccess() {
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(OPENAI_CHAT_RESPONSE)));
    }

    @Test
    void nonStreamingReturnsOpenAiShape() {
        // Arrange
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(OPENAI_CHAT_RESPONSE)));

        var body = Map.of(
                "model",    "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", "Hello")),
                "stream",   false
        );

        // Act
        ResponseEntity<Map> response = postJson("/v1/chat/completions", body);

        // Assert
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody()).containsKey("id");
        assertThat(response.getBody()).containsKey("choices");
        assertThat(response.getBody()).containsKey("usage");

        @SuppressWarnings("unchecked")
        var choices = (List<Map<String, Object>>) response.getBody().get("choices");
        assertThat(choices).hasSize(1);

        @SuppressWarnings("unchecked")
        var message = (Map<String, Object>) choices.get(0).get("message");
        assertThat(message.get("role")).isEqualTo("assistant");
        assertThat(message.get("content").toString()).isNotBlank();
    }

    @Test
    void deprecatedModelAliasResolvesAtTheFrontDoorAndSetsHeader() {
        // "gpt-4" is a deprecated alias → resolved to "gpt-4o" before routing → routes to OpenAI (WireMock).
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(OPENAI_CHAT_RESPONSE)));

        var body = Map.of(
                "model",    "gpt-4",
                "messages", List.of(Map.of("role", "user", "content", "Hello")),
                "stream",   false
        );

        ResponseEntity<Map> response = postJson("/v1/chat/completions", body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getFirst("X-Resolved-Model"))
                .isNotNull()
                .contains("gpt-4o")     // the model actually used
                .contains("gpt-4");     // echoes the original — never a silent swap
    }

    // SPINE-① CONTRACT CHANGE (deliberate — decision-table row 1, REQ-S3-07, invariant 6): a
    // blank model NEVER fails while E(r) has a member. The old 400-at-ingestion behavior (the
    // LiteLLM #9663 availability gap) is replaced by the ordered blank flow — key default →
    // semantic → tier → CHEAPEST eligible — so with no smart-routing config these serve from the
    // cheapest allowed model, disclosed via X-Model-Resolution.

    @Test
    void missingModelServesFromTheCheapestEligibleModel() {
        stubOpenAiSuccess();
        var body = Map.of("messages", List.of(Map.of("role", "user", "content", "Blank one, uniquely")));
        ResponseEntity<Map> response = postJson("/v1/chat/completions", body);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getFirst("X-Model-Resolution")).isNotNull();
    }

    @Test
    void emptyStringModelServesLikeBlank() {
        stubOpenAiSuccess();
        var body = Map.of("model", "", "messages",
                List.of(Map.of("role", "user", "content", "Blank two, uniquely")));
        assertThat(postJson("/v1/chat/completions", body).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void whitespaceOnlyModelServesLikeBlank() {
        stubOpenAiSuccess();
        var body = Map.of("model", "   ", "messages",
                List.of(Map.of("role", "user", "content", "Blank three, uniquely")));
        assertThat(postJson("/v1/chat/completions", body).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void streamingResponseHasEventStreamContentType() {
        // Arrange
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody(OPENAI_STREAM_RESPONSE)));

        var body = Map.of(
                "model",    "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", "Hello")),
                "stream",   true
        );

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.TEXT_EVENT_STREAM));

        // Act — use raw String body so we can inspect the SSE text
        ResponseEntity<String> response = restTemplate.postForEntity(
                "http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers),
                String.class
        );

        // Assert
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getContentType())
                .isNotNull()
                .satisfies(ct -> assertThat(ct.toString()).contains("text/event-stream"));
        // The body should contain at least one SSE data line and the terminal [DONE]
        assertThat(response.getBody()).contains("data:");
        assertThat(response.getBody()).contains("[DONE]");
    }

    @Test
    void missingModelFieldServesAndDisclosesTheResolution() {
        // SPINE-① contract change (see above): blank serves via the cheapest eligible model.
        stubOpenAiSuccess();
        var body = Map.of(
                // model is intentionally omitted
                "messages", List.of(Map.of("role", "user", "content", "Blank four, uniquely"))
        );

        ResponseEntity<Map> response = postJson("/v1/chat/completions", body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsKey("choices");
        assertThat(response.getHeaders().getFirst("X-Model-Resolution")).isNotNull();
    }

    @Test
    void emptyMessagesListReturns400() {
        var body = Map.of(
                "model",    "gpt-4o-mini",
                "messages", List.of()
        );

        ResponseEntity<Map> response = postJson("/v1/chat/completions", body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).containsKey("error");
    }

    // ── Error handling and fallback chain ─────────────────────────────────────

    /**
     * OpenAI 429 is a retryable RateLimitException. ModelRouter falls back to Anthropic,
     * which responds with a 200. Client receives the Anthropic fallback response.
     */
    /** Successor of gb3: a provider's 429 answer is surfaced (429 rate_limit_exceeded), not sent to Anthropic. */
    @Test
    void openAi429IsSurfacedAndNotSentAgain() {
        repeatPolicyRouter.setRepeatPolicy(dev.pointsman.gateway.routing.RepeatPolicy.EVIDENCE_ONLY);   // production policy
        // OpenAI returns 429
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(429)
                        .withHeader("Content-Type", "application/json")
                        .withBody(OPENAI_429_RESPONSE)));

        // Anthropic (same WireMock, different path) returns success
        openAiMock.stubFor(post(urlEqualTo("/v1/messages"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(ANTHROPIC_CHAT_RESPONSE)));

        var body = Map.of(
                "model",    "gpt-4o-mini",  // routes to OpenAI; its 429 is the caller's answer
                "messages", List.of(Map.of("role", "user", "content", "Hello")),
                "stream",   false
        );

        ResponseEntity<Map> response = postJson("/v1/chat/completions", body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        @SuppressWarnings("unchecked") Map<String, Object> error = (Map<String, Object>) response.getBody().get("error");
        assertThat(error.get("code")).isEqualTo("rate_limit_exceeded");
        openAiMock.verify(0, com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(urlEqualTo("/v1/messages")));
    }

    /**
     * OpenAI 500 is a retryable BadGatewayException. ModelRouter falls back to Anthropic.
     */
    /** Successor of gb3 (owner decision, 13 Nov 2026): this test pinned failover after the provider's 500 answer. The
     *  provider received the request and answered, so production now surfaces its mapped error and sends nothing again:
     *  502 provider_error carrying details.upstream_status 500, never upstream_outcome_unknown; Anthropic never asked. */
    @Test
    void openAi500IsSurfacedAndNotSentAgain() throws Exception {
        repeatPolicyRouter.setRepeatPolicy(dev.pointsman.gateway.routing.RepeatPolicy.EVIDENCE_ONLY);   // production policy
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(500)
                        .withHeader("Content-Type", "application/json")
                        .withBody(OPENAI_500_RESPONSE)));

        openAiMock.stubFor(post(urlEqualTo("/v1/messages"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(ANTHROPIC_CHAT_RESPONSE)));

        var body = Map.of(
                "model",    "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", "Hello")),
                "stream",   false
        );

        ResponseEntity<Map> response = postJson("/v1/chat/completions", body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        @SuppressWarnings("unchecked") Map<String, Object> error = (Map<String, Object>) response.getBody().get("error");
        assertThat(error.get("code")).isNotEqualTo("upstream_outcome_unknown");
        assertThat(error.get("type")).isEqualTo("provider_error");
        assertThat(String.valueOf(error.get("details"))).contains("upstream_status=500");
        openAiMock.verify(0, com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(urlEqualTo("/v1/messages")));
    }

    /**
     * Anthropic returns {@code "stop_reason": "end_turn"} natively.
     * The gateway must normalise this to OpenAI's {@code "finish_reason": "stop"}
     * so that every OpenAI-compatible client works regardless of which provider
     * actually served the request.
     *
     * <p>Mapping table exercised:
     * <pre>
     * Anthropic "end_turn"  →  OpenAI "stop"
     * </pre>
     */
    @Test
    void anthropicFinishReasonIsNormalisedToOpenAiConvention() {
        // Route to OpenAI first (gpt-4o-mini) — make it fail so Anthropic fallback is used
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(429)
                        .withHeader("Content-Type", "application/json")
                        .withBody(OPENAI_429_RESPONSE)));

        // Anthropic returns "stop_reason": "end_turn" — gateway must emit "stop"
        openAiMock.stubFor(post(urlEqualTo("/v1/messages"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(ANTHROPIC_CHAT_RESPONSE)));  // contains "stop_reason": "end_turn"

        var body = Map.of(
                "model",    "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", "Hello")),
                "stream",   false
        );

        ResponseEntity<Map> response = postJson("/v1/chat/completions", body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        @SuppressWarnings("unchecked")
        var choices = (List<Map<String, Object>>) response.getBody().get("choices");
        assertThat(choices).isNotEmpty();
        assertThat(choices.get(0).get("finish_reason")).isEqualTo("stop");
    }

    /**
     * Validation errors return 400 with OpenAI-compatible error envelope.
     * Verifies the error body shape (not just the status code).
     */
    @Test
    void validationErrorHasOpenAiErrorEnvelopeShape() {
        var body = Map.of(
                "model",    "gpt-4o-mini",
                "messages", List.of()   // empty → @NotEmpty violation
        );

        ResponseEntity<Map> response = postJson("/v1/chat/completions", body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        @SuppressWarnings("unchecked")
        var error = (java.util.Map<String, Object>) response.getBody().get("error");
        assertThat(error).containsKey("message").containsKey("type");
        assertThat(error.get("type")).isEqualTo("invalid_request_error");
    }

    // ── Model alias resolution ────────────────────────────────────────────────

    /**
     * The alias map in routing.yml maps {@code claude-3-haiku-20240307} to
     * {@code claude-haiku-4-5} before routing.  Anthropic receives the canonical
     * name and responds successfully.  The client sees a normal 200 response.
     */
    @Test
    void deprecatedModelAliasIsResolvedBeforeProviderCall() {
        // Anthropic stub — will be called with the canonical model name in the body
        openAiMock.stubFor(post(urlEqualTo("/v1/messages"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(ANTHROPIC_CHAT_RESPONSE)));

        var body = Map.of(
                "model",    "claude-3-haiku-20240307",   // deprecated — in alias map
                "messages", List.of(Map.of("role", "user", "content", "Hello")),
                "stream",   false
        );

        ResponseEntity<Map> response = postJson("/v1/chat/completions", body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsKey("choices");
    }

    /**
     * When a {@code claude-*} model name is a typo (not in the alias map),
     * Anthropic returns 404.  The router retries on the same provider with its
     * configured fallback model ({@code claude-haiku-4-5}) before cascading to
     * Ollama or OpenAI.  The client receives a successful 200 from Anthropic.
     *
     * <p>Implemented via a WireMock scenario: first call returns 404,
     * the intra-provider retry call returns 200.
     */
    @Test
    void claudeTypoModelResolvesByPrefixToTheKnownModel() {
        // CACHE-OFF-SLICE FIND (the deepest of the three): this test used to script the LEGACY
        // choreography — typo sent upstream, provider 404s, gateway retries intra-provider with
        // the fallback model. That path no longer exists: the ModelResolver now fixes the typo
        // PRE-FLIGHT ('claude-haiku-4-5-6' → 'claude-haiku-4-5' by PREFIX, X-Resolved-Model
        // header) — strictly better product behavior. The old test kept passing via silent
        // cache hits while validating a dead code path. This asserts TODAY'S contract.
        openAiMock.stubFor(post(urlEqualTo("/v1/messages"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(ANTHROPIC_CHAT_RESPONSE)));

        var body = Map.of(
                "model",    "claude-haiku-4-5-6",  // typo — NOT in alias map
                "messages", List.of(Map.of("role", "user", "content", "Hello")),
                "stream",   false
        );

        ResponseEntity<Map> response = postJson("/v1/chat/completions", body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsKey("choices");
        // The rewrite is announced to the caller…
        assertThat(response.getHeaders().getFirst("X-Resolved-Model"))
                .contains("claude-haiku-4-5").contains("prefix");
        // …and exactly ONE upstream call went out, carrying the RESOLVED model, not the typo.
        openAiMock.verify(1, postRequestedFor(urlEqualTo("/v1/messages"))
                .withRequestBody(matchingJsonPath("$.model", equalTo("claude-haiku-4-5"))));
    }

    /**
     * End-to-end guardrail enforcement (mirrors LiteLLM bugs #22949 "returns original input instead of
     * blocking" and #30573 "return 400 not 500"): a prompt containing a secret must be rejected with a
     * 400 OpenAI envelope <em>and the provider must never be called</em> (the guardrail short-circuits
     * before routing).
     */
    @Test
    @SuppressWarnings("unchecked")
    void guardrailBlocksSecretInPromptWith400AndNeverCallsProvider() {
        var body = Map.of(
                "model",    "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user",
                        "content", "please use my key sk-proj-ABCDEFGHIJKLMNOPQRSTUVWX to call the api")),
                "stream",   false
        );

        ResponseEntity<Map> response = postJson("/v1/chat/completions", body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        var error = (Map<String, Object>) response.getBody().get("error");
        assertThat(error.get("type")).isEqualTo("invalid_request_error");
        assertThat((String) error.get("message")).contains("guardrail").contains("secrets");
        // the secret never reached the provider — the input guardrail blocked before any routing
        openAiMock.verify(0, postRequestedFor(urlEqualTo("/v1/chat/completions")));
    }

    /**
     * A {@code stream:true} request that trips an INPUT guardrail must be rejected with a JSON 400
     * (not a half-started SSE stream) — the input guardrail short-circuits before the emitter is built.
     */
    @Test
    @SuppressWarnings("unchecked")
    void streamingRequestWithSecretIsBlockedBeforeStreamingStarts() {
        var body = Map.of(
                "model",    "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user",
                        "content", "stream this with my token sk-ant-api03-ABCDEFGHIJKLMNOPQRSTUV now")),
                "stream",   true
        );

        ResponseEntity<Map> response = postJson("/v1/chat/completions", body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        var error = (Map<String, Object>) response.getBody().get("error");
        assertThat((String) error.get("message")).contains("secrets");
        openAiMock.verify(0, postRequestedFor(urlEqualTo("/v1/chat/completions")));
    }

    /**
     * The {@code X-Guardrails} bypass header is ignored by default (`allow-request-override=false`), so
     * an untrusted caller can't disable a safety control: the secret is still blocked with a 400.
     */
    @Test
    @SuppressWarnings("unchecked")
    void xGuardrailsHeaderIsIgnoredWhenOverrideNotAllowed() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Guardrails", "secrets");   // attempt to skip the secrets rule
        var body = Map.of("model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", "key sk-proj-ABCDEFGHIJKLMNOPQRSTUVWX")),
                "stream", false);

        ResponseEntity<Map> response = restTemplate.postForEntity(
                "http://localhost:" + port + "/v1/chat/completions", new HttpEntity<>(body, headers), Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST); // override ignored → still blocked
        openAiMock.verify(0, postRequestedFor(urlEqualTo("/v1/chat/completions")));
    }

    // ── Utilities ──────────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private ResponseEntity<Map> postJson(String path, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.postForEntity(
                "http://localhost:" + port + path,
                new HttpEntity<>(body, headers),
                Map.class
        );
    }
}
