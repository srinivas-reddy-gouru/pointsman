package dev.pointsman.gateway.intake;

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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The global intake ceiling's contract, at limit 1 so every property is deterministic:
 * offered-load-over-capacity SHEDS as an immediate 503 with backpressure signalling (Retry-After +
 * the four-field envelope) — before auth, costing ~nothing — and capacity frees the moment the
 * in-flight request finishes. The streaming case is the crux: the permit belongs to the STREAM
 * (released by the AsyncListener on its terminal signal), not to the request thread.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.intake.max-in-flight=1")
@ActiveProfiles("test")
class IntakeBackpressureTest {

    private static final String SLOW_SYNC_RESPONSE = """
            {"id": "c1", "object": "chat.completion", "created": 1700000000, "model": "gpt-4o-mini",
             "choices": [{"index": 0, "message": {"role": "assistant", "content": "slow answer"},
                          "finish_reason": "stop"}],
             "usage": {"prompt_tokens": 5, "completion_tokens": 5, "total_tokens": 10}}""";

    private static final String SLOW_STREAM_RESPONSE =
            "data: {\"id\":\"s1\",\"object\":\"chat.completion.chunk\",\"model\":\"gpt-4o-mini\","
            + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Hi\"},"
            + "\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            // An explicit address makes port allocation and the client destination identical.
            // A wildcard dynamic listener overlapped Grammarly's specific loopback port on
            // macOS: the gateway received non-HTTP data while this mock saw no requests.
            .options(wireMockConfig().bindAddress("127.0.0.1").dynamicPort())
            .build();

    @DynamicPropertySource
    static void overrideProviderBaseUrls(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url",    () -> providerMock.baseUrl().replace("localhost", "127.0.0.1"));
        registry.add("spring.ai.anthropic.base-url", () -> providerMock.baseUrl().replace("localhost", "127.0.0.1"));
        registry.add("spring.ai.ollama.base-url",    () -> providerMock.baseUrl().replace("localhost", "127.0.0.1"));
    }

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate restTemplate;

    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void reset() {
        providerMock.resetAll();
    }

    @Test
    void overCapacityShedsFastWithBackpressureSignallingThenRecovers() throws Exception {
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json")
                .withBody(SLOW_SYNC_RESPONSE).withFixedDelay(1_500)));

        // Occupy the single permit with a slow request…
        CompletableFuture<ResponseEntity<String>> inFlight =
                CompletableFuture.supplyAsync(() -> postChat("A slow request holding the only permit.", false));
        await().atMost(5, TimeUnit.SECONDS)
                .until(() -> providerMock.getAllServeEvents().size() >= 1);   // it reached the provider

        // …and the next request must be SHED: immediate 503, before any auth/provider work.
        long start = System.nanoTime();
        ResponseEntity<String> shed = postChat("An over-capacity request that must shed.", false);
        long shedMs = (System.nanoTime() - start) / 1_000_000;

        assertThat(shed.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(shedMs).isLessThan(500L);                                  // fail-FAST, no queueing
        assertThat(shed.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("1");
        assertThat(shed.getHeaders().getFirst("X-Request-ID")).isNotBlank(); // correlation survives
        JsonNode error = json.readTree(shed.getBody()).path("error");
        assertThat(error.path("type").asText()).isEqualTo("overloaded_error");
        assertThat(error.path("code").asText()).isEqualTo("overloaded");
        assertThat(error.has("param")).isTrue();                              // four-field shape
        assertThat(providerMock.getAllServeEvents()).hasSize(1);              // the shed cost NOTHING upstream

        // The in-flight request is unharmed, and its completion frees the capacity.
        assertThat(inFlight.get(10, TimeUnit.SECONDS).getStatusCode()).isEqualTo(HttpStatus.OK);
        ResponseEntity<String> afterRecovery = postChat("A request after capacity freed.", false);
        assertThat(afterRecovery.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void aStreamHoldsItsPermitUntilTheStreamEndsNotUntilTheRequestThreadReturns() throws Exception {
        // Shape-appropriate stubs by PRIORITY: streamed requests (body carries stream=true) match
        // the higher-priority SSE stub; everything else — the mid/after-stream SYNC probes — falls
        // through to the JSON stub.
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .atPriority(1)
                // the gateway's OUTBOUND body carries stream=true only for streaming calls (sync
                // calls send an explicit stream=false, so bare $.stream existence matches both)
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath(
                        "$.stream", com.github.tomakehurst.wiremock.client.WireMock.equalTo("true")))
                .willReturn(aResponse()
                        .withStatus(200).withHeader("Content-Type", "text/event-stream")
                        .withBody(SLOW_STREAM_RESPONSE)
                        .withChunkedDribbleDelay(4, 2_000)));   // the stream lives ~2s past the request thread
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .atPriority(10)
                .willReturn(aResponse()
                        .withStatus(200).withHeader("Content-Type", "application/json")
                        .withBody(SLOW_SYNC_RESPONSE)));

        CompletableFuture<ResponseEntity<String>> streaming =
                CompletableFuture.supplyAsync(() -> postChat("A streaming request holding the permit.", true));
        await().atMost(5, TimeUnit.SECONDS)
                .until(() -> providerMock.getAllServeEvents().size() >= 1);

        // Mid-stream: the permit is HELD (AsyncListener owns the release) → the next request sheds.
        ResponseEntity<String> midStream = postChat("Over capacity while the stream runs.", false);
        assertThat(midStream.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

        // Stream completes → permit released → capacity is back. (The recovery probe polls briefly:
        // the AsyncListener fires on the container's completion callback, moments after the body.)
        assertThat(streaming.get(15, TimeUnit.SECONDS).getBody()).contains("[DONE]");
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(postChat("After the stream ended.", false).getStatusCode())
                        .isEqualTo(HttpStatus.OK));
    }

    @Test
    void actuatorStaysUngatedWhileTheDataPlaneIsSaturated() throws Exception {
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json")
                .withBody(SLOW_SYNC_RESPONSE).withFixedDelay(1_500)));

        CompletableFuture<ResponseEntity<String>> inFlight =
                CompletableFuture.supplyAsync(() -> postChat("Holding the permit for the ops check.", false));
        await().atMost(5, TimeUnit.SECONDS)
                .until(() -> providerMock.getAllServeEvents().size() >= 1);

        // Operators must still see a saturated instance.
        ResponseEntity<String> health = restTemplate.getForEntity(
                "http://localhost:" + port + "/actuator/health", String.class);
        assertThat(health.getStatusCode()).isEqualTo(HttpStatus.OK);
        inFlight.get(10, TimeUnit.SECONDS);
    }

    private ResponseEntity<String> postChat(String content, boolean stream) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        Map<String, Object> body = stream
                ? Map.of("model", "gpt-4o-mini",
                         "messages", List.of(Map.of("role", "user", "content", content)),
                         "stream", true)
                : Map.of("model", "gpt-4o-mini",
                         "messages", List.of(Map.of("role", "user", "content", content)));
        return restTemplate.exchange("http://localhost:" + port + "/v1/chat/completions",
                HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }
}
