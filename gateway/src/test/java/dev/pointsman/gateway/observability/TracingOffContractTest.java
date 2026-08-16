package dev.pointsman.gateway.observability;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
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
 * O-1's OFF-arm contract: with tracing off (the test profile's default — the same posture as the
 * benchmark's "off" arm), the request serves normally through every O-1 seam (resolve span, attempt
 * span, budget/guardrail events — all null-path no-ops) and the response carries NO {@code X-Trace-Id}
 * — the correlation header never lies about a trace that does not exist. {@code X-Request-ID} still
 * flows (it is log correlation, not tracing).
 *
 * <p>Mutation (flip-to-red): make the header unconditional (emit a fabricated id when tracing is off)
 * → {@link #tracingOffServesCleanlyWithNoTraceIdHeader()} reddens.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class TracingOffContractTest {

    @RegisterExtension
    static WireMockExtension openAiMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", openAiMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", openAiMock::baseUrl);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;

    @Test
    void tracingOffServesCleanlyWithNoTraceIdHeader() {
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"id":"c","object":"chat.completion","model":"gpt-4o-mini",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"off"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> res = rest.postForEntity(
                "http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "gpt-4o-mini",
                        "messages", List.of(Map.of("role", "user", "content", "tracing off"))),
                        headers), String.class);

        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("X-Trace-Id"))
                .as("tracing off → no X-Trace-Id (never a fabricated correlation)").isNull();
        assertThat(res.getHeaders().getFirst("X-Request-ID"))
                .as("X-Request-ID is log correlation and still flows").isNotNull();
    }
}
