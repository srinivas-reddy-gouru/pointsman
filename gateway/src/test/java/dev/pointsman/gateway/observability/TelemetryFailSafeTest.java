package dev.pointsman.gateway.observability;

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
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * MECHANICAL GATE (c): telemetry cannot fail the request. With tracing ON (and content capture ON
 * — the most instrumentation the gateway can run), degenerate-but-servable provider responses go
 * through the fully instrumented path and the request STILL SUCCEEDS: null usage, empty choices,
 * null finish_reason, and list-shaped request content parts. Every enrichment read is defensive —
 * no unguarded gets, no null attribute values.
 *
 * <p>The failure class this designs out: instrumentation crashing serving — LiteLLM #28486
 * ({@code datadog_llm_observability} AttributeError 500s every chat completion), #24516 (Prometheus
 * label mismatch crashing requests). Telemetry may lose a span; it must never lose a request.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@WithOtelTracing
@TestPropertySource(properties = "pointsman.observability.otel.capture-content=true")   // max instrumentation
class TelemetryFailSafeTest {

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

    @BeforeEach
    void reset() {
        OtelTestSpanConfig.reset();
        openAiMock.resetAll();
    }

    @Test
    void nullUsageStillServes() {
        stub("""
                {"id":"d1","object":"chat.completion","model":"gpt-4o-mini",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"no usage block"},"finish_reason":"stop"}],
                 "usage":null}""");
        ResponseEntity<String> resp = chat("degenerate: null usage");
        assertThat(resp.getStatusCode().value())
                .as("a null usage block must not fail the request (token attrs just go absent): %s",
                        resp.getBody())
                .isEqualTo(200);
    }

    @Test
    void emptyChoicesStillServes() {
        stub("""
                {"id":"d2","object":"chat.completion","model":"gpt-4o-mini",
                 "choices":[],
                 "usage":{"prompt_tokens":3,"completion_tokens":0,"total_tokens":3}}""");
        ResponseEntity<String> resp = chat("degenerate: empty choices");
        assertThat(resp.getStatusCode().value())
                .as("empty choices must not fail the request in any instrumentation hook: %s",
                        resp.getBody())
                .isEqualTo(200);
    }

    @Test
    void nullFinishReasonStillServes() {
        stub("""
                {"id":"d3","object":"chat.completion","model":"gpt-4o-mini",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"unfinished"},"finish_reason":null}],
                 "usage":{"prompt_tokens":4,"completion_tokens":2,"total_tokens":6}}""");
        ResponseEntity<String> resp = chat("degenerate: null finish_reason");
        assertThat(resp.getStatusCode().value())
                .as("null finish_reason must not fail reward/enrichment/finish-reason handling: %s",
                        resp.getBody())
                .isEqualTo(200);
    }

    @Test
    void listShapedRequestContentPartsStillServe() {
        stub("""
                {"id":"d4","object":"chat.completion","model":"gpt-4o-mini",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"parts handled"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":8,"completion_tokens":2,"total_tokens":10}}""");
        // Content as an ARRAY of parts (the OpenAI multimodal request shape) — the content-capture
        // handler and every guardrail/cache extractor must handle non-string content.
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> resp = rest.postForEntity(
                "http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of(
                        "model", "gpt-4o-mini",
                        "messages", List.of(Map.of(
                                "role", "user",
                                "content", List.of(Map.of("type", "text",
                                        "text", "degenerate: list content parts")))),
                        "stream", false), headers), String.class);
        assertThat(resp.getStatusCode().value())
                .as("list-shaped content parts must not fail the instrumented path: %s", resp.getBody())
                .isEqualTo(200);
    }

    private void stub(String body) {
        openAiMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(okJson(body)));
    }

    private ResponseEntity<String> chat(String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", "gpt-4o-mini",
                        "messages", List.of(Map.of("role", "user", "content", content)),
                        "stream", false), headers), String.class);
    }
}
