package dev.pointsman.gateway.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.exception.GatewayException;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * WIRE TRUTH for the model-row {@code reasoning_effort} (campaign 71, {@code GenerationControls}): a row that declares
 * it sends exactly that field on BOTH paths, with the quirked token field and stream usage intact; a row that declares
 * nothing sends the previous body, byte for byte in key set; and an upstream refusal of the value is a typed gateway
 * error, never a silent fallback to the default effort. Loopback stub, no real provider.
 */
class ReasoningEffortWireTest {

    private static HttpServer stub;
    private static String host;
    private static final Map<String, String> bodies = new ConcurrentHashMap<>();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, Object> GPT5_QUIRKS =
            Map.of("maxTokensField", "max_completion_tokens", "streamUsage", "stream_options");

    private final DynamicChatModelCache cache = new DynamicChatModelCache(new SimpleMeterRegistry());
    private final ModelRegistry registry = mock(ModelRegistry.class);

    @BeforeAll
    static void startStub() throws IOException {
        stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.createContext("/", ReasoningEffortWireTest::handle);
        stub.start();
        host = "http://127.0.0.1:" + stub.getAddress().getPort();
    }

    @AfterAll
    static void stopStub() {
        stub.stop(0);
    }

    @AfterEach
    void cleanUp() {
        cache.shutdown();
    }

    @Test
    void aRowEffortIsSentOnTheSyncWireAndNothingElseChanges() throws Exception {
        provider("re-sync", Map.of("reasoning_effort", "low")).complete(request());

        JsonNode body = body("re-sync");
        assertThat(keys(body)).containsExactlyInAnyOrder(
                "model", "messages", "max_completion_tokens", "stream", "reasoning_effort");
        assertThat(body.get("reasoning_effort").asText()).isEqualTo("low");
        assertThat(body.get("max_completion_tokens").asInt()).isEqualTo(64);
    }

    @Test
    void aRowEffortIsSentOnTheStreamingWireWithStreamUsageIntact() throws Exception {
        provider("re-stream", Map.of("reasoning_effort", "low")).stream(request())
                .collectList().block(Duration.ofSeconds(10));

        JsonNode body = body("re-stream");
        assertThat(keys(body)).containsExactlyInAnyOrder(
                "model", "messages", "max_completion_tokens", "stream", "stream_options", "reasoning_effort");
        assertThat(body.get("reasoning_effort").asText()).isEqualTo("low");
        assertThat(body.at("/stream_options/include_usage").asBoolean()).isTrue();
    }

    @Test
    void aRowWithoutAnEffortSendsThePreviousBodyOnBothPaths() throws Exception {
        provider("re-none", Map.of()).complete(request());
        assertThat(keys(body("re-none"))).containsExactlyInAnyOrder(
                "model", "messages", "max_completion_tokens", "stream");

        provider("re-none-s", Map.of()).stream(request()).collectList().block(Duration.ofSeconds(10));
        assertThat(keys(body("re-none-s"))).containsExactlyInAnyOrder(
                "model", "messages", "max_completion_tokens", "stream", "stream_options");
    }

    @Test
    void theNoReasoningValueIsSentVerbatimOnBothPaths() throws Exception {
        provider("re-none-value", Map.of("reasoning_effort", "none")).complete(request());
        assertThat(body("re-none-value").get("reasoning_effort").asText()).isEqualTo("none");
        provider("re-none-value-s", Map.of("reasoning_effort", "none")).stream(request())
                .collectList().block(Duration.ofSeconds(10));
        assertThat(body("re-none-value-s").get("reasoning_effort").asText()).isEqualTo("none");
    }

    @Test
    void operatorSelectedKimiNonThinkingReachesBothNativeWires() throws Exception {
        provider("kimi-sync", Map.of("thinking_mode", "disabled")).complete(request());
        JsonNode sync = body("kimi-sync");
        assertThat(sync.at("/thinking/type").asText()).isEqualTo("disabled");
        assertThat(sync.get("max_completion_tokens").asInt()).isEqualTo(64);
        assertThat(sync.has("reasoning_effort")).isFalse();

        provider("kimi-stream", Map.of("thinking_mode", "disabled")).stream(request())
                .collectList().block(Duration.ofSeconds(10));
        JsonNode stream = body("kimi-stream");
        assertThat(stream.at("/thinking/type").asText()).isEqualTo("disabled");
        assertThat(stream.get("max_completion_tokens").asInt()).isEqualTo(64);
        assertThat(stream.at("/stream_options/include_usage").asBoolean()).isTrue();
        assertThat(stream.has("reasoning_effort")).isFalse();
    }

    @Test
    void aValueOutsideTheClosedSetThatReachedTheSnapshotIsNeverSent() throws Exception {
        // The reader strips such a value before the snapshot exists (ModelRegistryTest); this is the second line.
        provider("re-bad-value", Map.of("reasoning_effort", "LOW ")).complete(request());
        assertThat(body("re-bad-value").has("reasoning_effort")).isFalse();
    }

    @Test
    void anUpstreamRefusalOfTheValueIsATypedErrorOnBothPaths() {
        assertThatThrownBy(() -> provider("refuse", Map.of("reasoning_effort", "minimal")).complete(request()))
                .isInstanceOf(GatewayException.class);
        assertThat(bodies.get("/refuse/v1/chat/completions")).contains("\"reasoning_effort\":\"minimal\"");

        assertThatThrownBy(() -> provider("refuse-s", Map.of("reasoning_effort", "minimal")).stream(request())
                .collectList().block(Duration.ofSeconds(10)))
                .isInstanceOf(GatewayException.class);
    }

    // ── Fixtures ──────────────────────────────────────────────────────────────

    private OpenAiCompatibleProvider provider(String name, Map<String, Object> capabilities) {
        RegistrySnapshot.ProviderEntry row = new RegistrySnapshot.ProviderEntry(
                name, "openai_compatible", host + "/" + name, GPT5_QUIRKS, Map.of(), 10_000, true, "env:HOME", true);
        RegistrySnapshot snap = new RegistrySnapshot(1L,
                Map.of("stub-model", new RegistrySnapshot.ModelEntry(name, "stub-model",
                        null, null, null, null, capabilities, null, null, List.of())),
                Map.of(), Map.of(), Map.of(name, row));
        when(registry.snapshot()).thenReturn(snap);
        return new OpenAiCompatibleProvider(name, registry, cache, new ProviderExceptionMapper(List.of()));
    }

    private static ChatCompletionRequest request() {
        return new ChatCompletionRequest("stub-model", List.of(new ChatMessage("user", "ping")), 64, null, false);
    }

    private static JsonNode body(String name) throws IOException {
        return JSON.readTree(bodies.get("/" + name + "/v1/chat/completions"));
    }

    private static Set<String> keys(JsonNode body) {
        Set<String> keys = new HashSet<>();
        body.fieldNames().forEachRemaining(keys::add);
        return keys;
    }

    private static void handle(HttpExchange exchange) throws IOException {
        String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String path = exchange.getRequestURI().getPath();
        bodies.put(path, requestBody);
        if (path.startsWith("/refuse")) {
            byte[] err = ("{\"error\":{\"message\":\"Unsupported value: 'reasoning_effort'\",\"type\":"
                    + "\"invalid_request_error\",\"param\":\"reasoning_effort\",\"code\":\"unsupported_value\"}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(400, err.length);
            exchange.getResponseBody().write(err);
            exchange.close();
            return;
        }
        if (requestBody.contains("\"stream\":true")) {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                sse(out, "{\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"stub-model\","
                        + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                        + "\"finish_reason\":null}]}");
                sse(out, "{\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"stub-model\","
                        + "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],"
                        + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}}");
                sse(out, "[DONE]");
            }
            return;
        }
        byte[] ok = ("{\"id\":\"x\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"stub-model\","
                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},"
                + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,"
                + "\"total_tokens\":5}}").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, ok.length);
        exchange.getResponseBody().write(ok);
        exchange.close();
    }

    private static void sse(OutputStream out, String data) throws IOException {
        out.write(("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
