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
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * When the operator opts in with {@code allow-request-override=true}, the {@code X-Guardrails} header
 * lets a trusted caller skip a named guardrail for one request - here, bypassing the `secrets` rule so
 * a request that would normally be blocked is allowed through to the provider.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.guardrails.allow-request-override=true")
@ActiveProfiles("test")
class GuardrailOverrideIntegrationTest {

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
    @SuppressWarnings("unchecked")
    void xGuardrailsHeaderSkipsTheNamedRuleWhenOverrideAllowed() {
        openAiMock.stubFor(post(urlEqualTo("/v1/chat/completions"))
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(ANSWER)));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Guardrails", "secrets");   // explicitly skip the secrets rule for this call
        var body = Map.of("model", "gpt-4o-mini",
                "messages", List.of(Map.of("role", "user", "content", "rotate key sk-proj-ABCDEFGHIJKLMNOPQRSTUVWX")),
                "stream", false);

        ResponseEntity<Map> response = restTemplate.postForEntity(
                "http://localhost:" + port + "/v1/chat/completions", new HttpEntity<>(body, headers), Map.class);

        // the request that the `secrets` rule would normally block is allowed through to the provider
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        openAiMock.verify(postRequestedFor(urlEqualTo("/v1/chat/completions")));
    }
}
