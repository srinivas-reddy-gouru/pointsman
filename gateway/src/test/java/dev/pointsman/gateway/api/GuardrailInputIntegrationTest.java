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
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.notMatching;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end INPUT-guardrail enforcement with {@code pii} in {@code enforce} + {@code redact} mode.
 * Proves the prompt is scrubbed <em>before</em> the provider sees it — the provider receives
 * {@code [REDACTED_EMAIL]}, never the raw address (the "doesn't scrub the effective request" class,
 * LiteLLM #8359).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "pointsman.guardrails.rules.pii.enabled=true",
        "pointsman.guardrails.rules.pii.mode=enforce",
        "pointsman.guardrails.rules.pii.action=redact"
})
@ActiveProfiles("test")
class GuardrailInputIntegrationTest {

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

    private static final String ANSWER = """
            {
              "id": "c", "object": "chat.completion", "created": 1700000000, "model": "gpt-4o-mini",
              "choices": [{"index": 0, "message": {"role": "assistant", "content": "ok"}, "finish_reason": "stop"}],
              "usage": {"prompt_tokens": 5, "completion_tokens": 1, "total_tokens": 6}
            }
            """;

    @Test
    void inputPiiIsScrubbedBeforeReachingTheProvider() {
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(ANSWER)));

        var body = Map.of("model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", "my email is jane@example.com, please note it")),
                "stream", false);

        ResponseEntity<Map> response = restTemplate.postForEntity(
                "http://localhost:" + port + "/v1/chat/completions", json(body), Map.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        // the provider got the redacted prompt and never the raw email
        openAiMock.verify(postRequestedFor(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(containing("[REDACTED_EMAIL]")));
        openAiMock.verify(postRequestedFor(urlEqualTo("/v1/chat/completions"))
                .withRequestBody(notMatching("(?s).*jane@example\\.com.*")));
    }

    private static HttpEntity<Object> json(Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>(body, headers);
    }
}
