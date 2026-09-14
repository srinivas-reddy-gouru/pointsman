package dev.pointsman.gateway.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.ModelRouter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * WIRE TRUTH for the quirk set: what actually leaves the gateway (and what comes back to the
 * client) when quirks are configured — proven against an in-JVM loopback stub, no real provider.
 *
 * <p>This is also the quirks edition of the #28146 guard ({@code RateLimitHeadersAndBodyIsolationTest}):
 * commit 3 is request-SHAPING code, exactly the class of code that leaked internal state in
 * LiteLLM, so the outbound body of a quirks-configured provider is asserted by EXACT key set —
 * spec fields only, nothing internal, quirks may rename/add only their own contract fields.
 */
class QuirkWireTest {

    private static HttpServer stub;
    private static String host;
    private static final Map<String, String> capturedBodies = new ConcurrentHashMap<>();
    private static final Map<String, String> capturedDispatchIds = new ConcurrentHashMap<>();
    private static final ObjectMapper JSON = new ObjectMapper();

    private final DynamicChatModelCache cache = new DynamicChatModelCache(new SimpleMeterRegistry());
    private final ModelRegistry registry = mock(ModelRegistry.class);

    @BeforeAll
    static void startStub() throws IOException {
        stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.createContext("/", QuirkWireTest::handle);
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
        MDC.remove(ModelRouter.INCLUDE_REASONING);
    }

    // ── The #28146-class guard: quirked outbound bodies carry ONLY spec fields ──

    @Test
    void aFullyQuirkedSyncBodyContainsExactlyTheSpecFieldsNothingInternal() throws Exception {
        OpenAiCompatibleProvider provider = providerWith("g-sync", Map.of(
                "maxTokensField", "max_completion_tokens",
                "streamUsage", "stream_options",            // stream-only: must NOT appear on sync
                "reasoningField", "reasoning_content"));

        provider.complete(request(0.7));

        JsonNode body = JSON.readTree(capturedBodies.get("/g-sync/v1/chat/completions"));
        Set<String> topLevel = new HashSet<>();
        body.fieldNames().forEachRemaining(topLevel::add);

        // EXACT set — a new key appearing here is the #28146 bug by definition.
        assertThat(topLevel).containsExactlyInAnyOrder(
                "model", "messages", "max_completion_tokens", "temperature", "stream");
        assertThat(body.get("stream").asBoolean()).isFalse();
        assertThat(body.get("max_completion_tokens").asInt()).isEqualTo(64);
        assertThat(body.has("max_tokens")).isFalse();          // renamed, not duplicated

        Set<String> messageKeys = new HashSet<>();
        body.at("/messages/0").fieldNames().forEachRemaining(messageKeys::add);
        assertThat(messageKeys).containsExactlyInAnyOrder("role", "content");

        String lower = capturedBodies.get("/g-sync/v1/chat/completions").toLowerCase();
        for (String forbidden : List.of("rate_limit", "ratelimit", "remaining", "acquisition",
                "reservation", "descriptor", "identity", "keyhash", "tenant", "org_id", "virtual",
                "credential", "quirk", "provider_id", "fingerprint", "env:")) {
            assertThat(lower).as("outbound body must not leak '%s'", forbidden).doesNotContain(forbidden);
        }
    }

    @Test
    void aFullyQuirkedStreamingBodyAddsExactlyStreamOptionsIncludeUsage() throws Exception {
        OpenAiCompatibleProvider provider = providerWith("g-stream", Map.of(
                "maxTokensField", "max_completion_tokens",
                "streamUsage", "stream_options",
                "reasoningField", "reasoning_content"));

        provider.stream(request(0.7)).collectList().block(Duration.ofSeconds(10));

        JsonNode body = JSON.readTree(capturedBodies.get("/g-stream/v1/chat/completions"));
        Set<String> topLevel = new HashSet<>();
        body.fieldNames().forEachRemaining(topLevel::add);
        assertThat(topLevel).containsExactlyInAnyOrder(
                "model", "messages", "max_completion_tokens", "temperature", "stream", "stream_options");
        assertThat(body.get("stream").asBoolean()).isTrue();
        assertThat(body.at("/stream_options/include_usage").asBoolean()).isTrue();
    }

    @Test
    void aDefaultRowSendsTheUnquirkedOpenAiShape() throws Exception {
        OpenAiCompatibleProvider provider = providerWith("g-plain", Map.of());

        provider.complete(request(0.7));

        JsonNode body = JSON.readTree(capturedBodies.get("/g-plain/v1/chat/completions"));
        assertThat(body.get("max_tokens").asInt()).isEqualTo(64);       // the default field
        assertThat(body.has("max_completion_tokens")).isFalse();
        assertThat(body.has("stream_options")).isFalse();
    }

    // ── temperatureClamp ──────────────────────────────────────────────────────

    @Test
    void anOutOfRangeTemperatureIsClampedOnTheWire() throws Exception {
        OpenAiCompatibleProvider provider = providerWith("g-clamp",
                Map.of("temperatureClamp", List.of(0.0, 1.0)));

        provider.complete(request(1.7));

        JsonNode body = JSON.readTree(capturedBodies.get("/g-clamp/v1/chat/completions"));
        assertThat(body.get("temperature").asDouble()).isEqualTo(1.0);
    }

    // ── systemRole: developer (BOTH paths — the wire rewrite + its streaming decorator) ──

    @Test
    void developerRoleIsRenamedOnTheSyncWire() throws Exception {
        OpenAiCompatibleProvider provider = providerWith("g-dev", Map.of("systemRole", "developer"));

        provider.complete(request(0.7));

        JsonNode body = JSON.readTree(capturedBodies.get("/g-dev/v1/chat/completions"));
        assertThat(body.at("/messages/0/role").asText()).isEqualTo("developer");
        assertThat(body.at("/messages/1/role").asText()).isEqualTo("user");
    }

    @Test
    void developerRoleIsRenamedOnTheStreamingWireToo() throws Exception {
        OpenAiCompatibleProvider provider = providerWith("g-dev-s", Map.of("systemRole", "developer"));

        List<ChatChunk> chunks = provider.stream(request(0.7)).collectList().block(Duration.ofSeconds(10));

        JsonNode body = JSON.readTree(capturedBodies.get("/g-dev-s/v1/chat/completions"));
        assertThat(body.at("/messages/0/role").asText()).isEqualTo("developer");
        assertThat(chunks).isNotEmpty();                    // the decorated stream still flows
    }

    // ── systemRole: prepend_user ──────────────────────────────────────────────

    @Test
    void prependUserFoldsTheSystemMessageOnTheWire() throws Exception {
        OpenAiCompatibleProvider provider = providerWith("g-fold", Map.of("systemRole", "prepend_user"));

        provider.complete(request(0.7));

        JsonNode body = JSON.readTree(capturedBodies.get("/g-fold/v1/chat/completions"));
        assertThat(body.get("messages")).hasSize(1);
        assertThat(body.at("/messages/0/role").asText()).isEqualTo("user");
        assertThat(body.at("/messages/0/content").asText()).isEqualTo("be terse\n\nping");
    }

    // ── reasoningField: BOTH directions, BOTH paths ───────────────────────────

    @Test
    void reasoningIsDroppedFromTheSyncResponseByDefault() {
        OpenAiCompatibleProvider provider = providerWith("g-r1",
                Map.of("reasoningField", "reasoning_content"));

        ChatCompletionResponse response = provider.complete(request(0.7));   // NO opt-in header

        assertThat(response.choices().get(0).message().content()).isEqualTo("the answer");
        assertThat(response.choices().get(0).message().reasoningContent())
                .as("strict compliance: reasoning must be dropped without the opt-in")
                .isNull();
    }

    @Test
    void reasoningPassesThroughTheSyncResponseOnHeaderOptIn() {
        OpenAiCompatibleProvider provider = providerWith("g-r2",
                Map.of("reasoningField", "reasoning_content"));

        MDC.put(ModelRouter.INCLUDE_REASONING, "true");     // X-Include-Reasoning: true
        ChatCompletionResponse response = provider.complete(request(0.7));

        assertThat(response.choices().get(0).message().content()).isEqualTo("the answer");
        assertThat(response.choices().get(0).message().reasoningContent())
                .isEqualTo("stub chain of thought");
    }

    @Test
    void reasoningDeltasAreDroppedFromTheStreamByDefault() {
        OpenAiCompatibleProvider provider = providerWith("g-r3",
                Map.of("reasoningField", "reasoning_content"));

        List<ChatChunk> chunks = provider.stream(request(0.7)).collectList().block(Duration.ofSeconds(10));

        assertThat(chunks).isNotEmpty();
        assertThat(chunks).allSatisfy(chunk ->
                assertThat(chunk.choices().get(0).delta().reasoningContent()).isNull());
        // The answer itself still streams.
        String streamed = chunks.stream()
                .map(c -> c.choices().get(0).delta().content())
                .filter(java.util.Objects::nonNull)
                .reduce("", String::concat);
        assertThat(streamed).isEqualTo("the answer");
    }

    @Test
    void reasoningDeltasPassThroughTheStreamOnHeaderOptIn() {
        OpenAiCompatibleProvider provider = providerWith("g-r4",
                Map.of("reasoningField", "reasoning_content"));

        MDC.put(ModelRouter.INCLUDE_REASONING, "true");
        List<ChatChunk> chunks = provider.stream(request(0.7)).collectList().block(Duration.ofSeconds(10));

        String reasoning = chunks.stream()
                .map(c -> c.choices().get(0).delta().reasoningContent())
                .filter(java.util.Objects::nonNull)
                .reduce("", String::concat);
        assertThat(reasoning).isEqualTo("stub chain of thought");
    }

    // ── A provider that returns NO reasoning + quirk absent: nothing invented ──

    @Test
    void withoutTheQuirkNoReasoningAppearsEvenWithTheOptInHeader() {
        OpenAiCompatibleProvider provider = providerWith("g-r5", Map.of());   // quirk NOT set

        MDC.put(ModelRouter.INCLUDE_REASONING, "true");
        ChatCompletionResponse response = provider.complete(request(0.7));

        // The opt-in alone must not surface reasoning — the ROW declares the provider's dialect.
        assertThat(response.choices().get(0).message().reasoningContent()).isNull();
    }

    // ── Phase B, slice B2: a row-backed provider's own clients carry the dispatch id ──

    @Test
    void aRowBackedSyncSendCarriesItsDispatchIdAndARowCannotSpoofIt() {
        OpenAiCompatibleProvider provider = providerWith("g-dispatch-sync", Map.of(),
                Map.of(DispatchHeader.NAME, "spoofed-by-the-row"));
        java.util.UUID id = java.util.UUID.randomUUID();

        DispatchHeader.withSync(id, () -> provider.complete(request(0.7)));
        provider.complete(request(0.7));   // no id carried: only the row's own value could appear

        assertThat(capturedDispatchIds.get("/g-dispatch-sync/v1/chat/completions"))
                .as("the last send carried no id, so the row's preset reached the wire").isEqualTo("spoofed-by-the-row");
        DispatchHeader.withSync(id, () -> provider.complete(request(0.7)));
        assertThat(capturedDispatchIds).containsEntry("/g-dispatch-sync/v1/chat/completions", id.toString());
    }

    @Test
    void aRowBackedStreamCarriesItsDispatchIdAndARowCannotSpoofIt() {
        OpenAiCompatibleProvider provider = providerWith("g-dispatch-stream", Map.of(),
                Map.of(DispatchHeader.NAME, "spoofed-by-the-row"));
        java.util.UUID id = java.util.UUID.randomUUID();

        DispatchHeader.withStream(id, provider.stream(request(0.7))).collectList().block(Duration.ofSeconds(10));

        assertThat(capturedDispatchIds).containsEntry("/g-dispatch-stream/v1/chat/completions", id.toString());
    }

    // ── Fixtures ──────────────────────────────────────────────────────────────

    private OpenAiCompatibleProvider providerWith(String name, Map<String, Object> quirks) {
        return providerWith(name, quirks, Map.of());
    }

    private OpenAiCompatibleProvider providerWith(String name, Map<String, Object> quirks, Map<String, Object> extraHeaders) {
        RegistrySnapshot.ProviderEntry row = new RegistrySnapshot.ProviderEntry(
                name, "openai_compatible", host + "/" + name,
                quirks, extraHeaders, 10_000, true, "env:HOME", true);
        RegistrySnapshot snap = new RegistrySnapshot(1L,
                Map.of("stub-model", new RegistrySnapshot.ModelEntry(name, "stub-model",
                        null, null, null, null, Map.of(), null, null, List.of())),
                Map.of(), Map.of(), Map.of(name, row));
        when(registry.snapshot()).thenReturn(snap);
        return new OpenAiCompatibleProvider(name, registry, cache,
                new ProviderExceptionMapper(List.of()));
    }

    private static ChatCompletionRequest request(double temperature) {
        return new ChatCompletionRequest("stub-model",
                List.of(new ChatMessage("system", "be terse"), new ChatMessage("user", "ping")),
                64, temperature, false);
    }

    // ── The stub: records every request body; answers sync JSON or SSE by Accept ──

    private static void handle(HttpExchange exchange) throws IOException {
        String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        capturedBodies.put(exchange.getRequestURI().getPath(), requestBody);
        String dispatchId = exchange.getRequestHeaders().getFirst(DispatchHeader.NAME);
        capturedDispatchIds.put(exchange.getRequestURI().getPath(), dispatchId == null ? "<absent>" : dispatchId);

        boolean streaming = requestBody.contains("\"stream\":true");
        if (streaming) {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                writeSse(out, "{\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                        + "\"model\":\"stub-model\",\"choices\":[{\"index\":0,\"delta\":"
                        + "{\"role\":\"assistant\",\"reasoning_content\":\"stub chain of thought\"},"
                        + "\"finish_reason\":null}]}");
                writeSse(out, "{\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                        + "\"model\":\"stub-model\",\"choices\":[{\"index\":0,\"delta\":"
                        + "{\"content\":\"the answer\"},\"finish_reason\":null}]}");
                writeSse(out, "{\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                        + "\"model\":\"stub-model\",\"choices\":[{\"index\":0,\"delta\":{},"
                        + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":3,"
                        + "\"completion_tokens\":2,\"total_tokens\":5}}");
                writeSse(out, "[DONE]");
            }
        } else {
            byte[] body = ("{\"id\":\"chatcmpl-stub\",\"object\":\"chat.completion\",\"created\":1,"
                    + "\"model\":\"stub-model\",\"choices\":[{\"index\":0,\"message\":"
                    + "{\"role\":\"assistant\",\"content\":\"the answer\","
                    + "\"reasoning_content\":\"stub chain of thought\"},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        }
    }

    private static void writeSse(OutputStream out, String data) throws IOException {
        out.write(("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
