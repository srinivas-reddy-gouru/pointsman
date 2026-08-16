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

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end OUTPUT-guardrail enforcement with {@code response-pii} in {@code enforce} mode. Proves the
 * answer is redacted before it reaches the client — for non-streaming <em>and</em> for streaming, where
 * the request is buffered-and-replayed because a live stream can't be redacted (audit A-G3).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.guardrails.rules.response-pii.enabled=true",
        "pointsman.guardrails.rules.response-pii.mode=enforce"
})
@ActiveProfiles("test")
class GuardrailOutputIntegrationTest {

    @RegisterExtension
    static WireMockExtension openAiMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    @DynamicPropertySource
    static void providerUrls(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", openAiMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", openAiMock::baseUrl);
    }

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate restTemplate;

    private static final String PII_ANSWER = """
            {
              "id": "chatcmpl-x", "object": "chat.completion", "created": 1700000000, "model": "gpt-4o-mini",
              "choices": [{"index": 0, "message": {"role": "assistant",
                          "content": "sure, you can reach me at bob@example.com anytime"}, "finish_reason": "stop"}],
              "usage": {"prompt_tokens": 5, "completion_tokens": 9, "total_tokens": 14}
            }
            """;

    @Test
    void nonStreamingResponseIsRedactedBeforeReachingClient() {
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(PII_ANSWER)));

        var body = Map.of("model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", "what's your email, sync test")),
                "stream", false);

        ResponseEntity<Map> response = restTemplate.postForEntity(url(), json(body), Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        @SuppressWarnings("unchecked")
        var choices = (List<Map<String, Object>>) response.getBody().get("choices");
        @SuppressWarnings("unchecked")
        var message = (Map<String, Object>) choices.get(0).get("message");
        assertThat((String) message.get("content")).contains("[REDACTED_EMAIL]").doesNotContain("bob@example.com");
    }

    @Test
    void streamingRequestIsBufferedAndRedactedNotLeakedLive() {
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(PII_ANSWER)));

        var body = Map.of("model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", "what's your email, stream test")),
                "stream", true);

        // The buffered SSE comes back as the full body string; the PII must be masked in every chunk.
        ResponseEntity<String> response = restTemplate.postForEntity(url(), json(body), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("[REDACTED_EMAIL]").doesNotContain("bob@example.com");
    }

    private String url() {
        return "http://localhost:" + port + "/v1/chat/completions";
    }

    private static HttpEntity<Object> json(Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(body, headers);
    }
}
