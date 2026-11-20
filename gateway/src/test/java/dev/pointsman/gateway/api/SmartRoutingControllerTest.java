package dev.pointsman.gateway.api;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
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
 * Integration tests for the smart-routing (blank-model) path.
 *
 * <p>Uses a separate Spring context with smart-routing-enabled=true and three tiers configured,
 * so tests can verify mode inference, X-Routing-Mode overrides, and cascading fallback independently
 * of the main ChatCompletionsControllerTest which runs with smart routing disabled.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "pointsman.routing.smart-routing-enabled=true",
                "pointsman.routing.default-tier=gpt-4o-mini",
                "pointsman.routing.balanced-tier=gpt-4o-mini",
                "pointsman.routing.quality-tier=gpt-4o-mini"
        }
)
@ActiveProfiles("test")
class SmartRoutingControllerTest {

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

    private static final String OPENAI_CHAT_RESPONSE = """
            {
              "id": "chatcmpl-smart",
              "object": "chat.completion",
              "created": 1700000001,
              "model": "gpt-4o-mini",
              "choices": [{
                "index": 0,
                "message": {"role": "assistant", "content": "Smart reply"},
                "finish_reason": "stop"
              }],
              "usage": {"prompt_tokens": 5, "completion_tokens": 2, "total_tokens": 7}
            }
            """;

    // ── Blank model → smart routing engaged ──────────────────────────────────────

    @Test
    void blankModelWithSmartRoutingEnabledRoutes() {
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(OPENAI_CHAT_RESPONSE)));

        // No model provided — smart routing should pick the default-tier (gpt-4o-mini)
        var body = Map.of("messages", List.of(Map.of("role", "user", "content", "Hello")));
        ResponseEntity<Map> response = postJson("/v1/chat/completions", body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsKey("choices");
    }

    @Test
    void blankModelSetsXRoutingModeResponseHeader() {
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(OPENAI_CHAT_RESPONSE)));

        var body = Map.of("messages", List.of(Map.of("role", "user", "content", "Hi")));
        ResponseEntity<Map> response = postJson("/v1/chat/completions", body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        // A short message → COST mode
        assertThat(response.getHeaders().getFirst("X-Routing-Mode")).isEqualTo("cost");
    }

    // ── X-Routing-Mode header override ──────────────────────────────────────────

    @Test
    void xRoutingModeHeaderOverridesInferredMode() {
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(OPENAI_CHAT_RESPONSE)));

        // Short message would infer COST but header forces QUALITY
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Routing-Mode", "quality");

        var body = Map.of("messages", List.of(Map.of("role", "user", "content", "Hi")));
        ResponseEntity<Map> response = restTemplate.postForEntity(
                "http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers), Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getFirst("X-Routing-Mode")).isEqualTo("quality");
    }

    @Test
    void invalidXRoutingModeHeaderIsTreatedAsNoOverride() {
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(OPENAI_CHAT_RESPONSE)));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Routing-Mode", "turbo");   // not a valid mode

        var body = Map.of("messages", List.of(Map.of("role", "user", "content", "Hi")));
        ResponseEntity<Map> response = restTemplate.postForEntity(
                "http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers), Map.class);

        // Invalid mode → inferred COST for a short message → still routes successfully
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getFirst("X-Routing-Mode")).isEqualTo("cost");
    }

    // ── Model provided → smart routing bypassed ──────────────────────────────────

    @Test
    void explicitModelBypassesSmartRouting() {
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody(OPENAI_CHAT_RESPONSE)));

        var body = Map.of(
                "model",    "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", "Hi")));
        ResponseEntity<Map> response = postJson("/v1/chat/completions", body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        // Explicit model → no X-Routing-Mode header set by the smart path
        assertThat(response.getHeaders().getFirst("X-Routing-Mode")).isNull();
    }

    // ── Utilities ────────────────────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private ResponseEntity<Map> postJson(String path, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.postForEntity(
                "http://localhost:" + port + path,
                new HttpEntity<>(body, headers), Map.class);
    }
}
