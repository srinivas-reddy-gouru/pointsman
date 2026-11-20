package dev.pointsman.gateway.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.config.ProviderTemperatureDefaultsConfig;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.model.anthropic.autoconfigure.AnthropicChatAutoConfiguration;
import org.springframework.ai.model.openai.autoconfigure.OpenAiChatAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.retry.autoconfigure.SpringAiRetryAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.web.client.RestClientAutoConfiguration;
import org.springframework.boot.autoconfigure.web.reactive.function.client.WebClientAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * KI-12, on the WIRE: what temperature actually leaves the gateway, for both construction paths (registry rows, and the
 * code-backed OpenAI and Anthropic adapters built by Spring AI's own auto-configuration), sync and streaming.
 *
 * <p>Before the fix an omitted temperature went out as 0.7 (OpenAI: rows and code-backed) or 0.8 (Anthropic) - Spring
 * AI's built-in defaults, chosen by nobody - and gpt-5-nano refused it (400, campaign 66). The contract pinned here:
 * the caller's value, including 0, is sent as given; a deliberate operator default (a row's single-valued
 * {@code temperatureClamp}, or an explicitly configured {@code spring.ai.*.chat.options.temperature}) applies when the
 * caller sent none; otherwise NO temperature is sent and the provider's default applies. Caps, model ids and the stream
 * usage request survive the merge.
 *
 * <p>Red evidence: with the two fix lines neutralised (no empty default options on rows; the post-binding processor a
 * no-op) every omission assertion here fails with 0.7 / 0.8 on the wire (campaign 68, B1 red run).
 */
class TemperatureOmissionWireTest {

    private static HttpServer stub;
    private static String host;
    private static final Map<String, String> bodies = new ConcurrentHashMap<>();
    private static final ObjectMapper JSON = new ObjectMapper();

    private final DynamicChatModelCache cache = new DynamicChatModelCache(new SimpleMeterRegistry());
    private final ModelRegistry registry = mock(ModelRegistry.class);

    @BeforeAll
    static void startStub() throws IOException {
        stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.createContext("/", TemperatureOmissionWireTest::handle);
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

    // ── registry rows (DynamicChatModelCache) ──────────────────────────────────

    @Test
    @DisplayName("row, sync and stream: an omitted temperature is not sent; cap, model and stream usage survive")
    void rowOmissionSendsNoTemperature() throws Exception {
        OpenAiCompatibleProvider provider = row("r-omit", Map.of("maxTokensField", "max_completion_tokens",
                "streamUsage", "stream_options"));
        provider.complete(request("stub-model", null));
        JsonNode sync = body("/r-omit/v1/chat/completions");
        assertThat(sync.has("temperature")).as("sync body: " + sync).isFalse();
        assertThat(sync.get("model").asText()).isEqualTo("stub-model");
        assertThat(sync.get("max_completion_tokens").asInt()).isEqualTo(64);

        provider.stream(request("stub-model", null)).collectList().block(Duration.ofSeconds(10));
        JsonNode stream = body("/r-omit/v1/chat/completions");
        assertThat(stream.has("temperature")).as("stream body: " + stream).isFalse();
        assertThat(stream.get("stream").asBoolean()).isTrue();
        assertThat(stream.at("/stream_options/include_usage").asBoolean()).isTrue();
        assertThat(stream.get("max_completion_tokens").asInt()).isEqualTo(64);
    }

    @Test
    @DisplayName("row: an explicit 0 and an explicit 0.9 are sent exactly, sync and stream")
    void rowExplicitValuesAreSentAsGiven() throws Exception {
        OpenAiCompatibleProvider provider = row("r-explicit", Map.of());
        provider.complete(request("stub-model", 0.0));
        assertThat(body("/r-explicit/v1/chat/completions").get("temperature").asDouble()).isEqualTo(0.0);
        provider.stream(request("stub-model", 0.9)).collectList().block(Duration.ofSeconds(10));
        assertThat(body("/r-explicit/v1/chat/completions").get("temperature").asDouble()).isEqualTo(0.9);
    }

    @Test
    @DisplayName("row: a single-valued temperatureClamp is the deliberate operator default when the caller sends none")
    void rowSingleValuedClampIsTheOperatorDefault() throws Exception {
        OpenAiCompatibleProvider provider = row("r-pinned", Map.of("temperatureClamp", List.of(1.0, 1.0)));
        provider.complete(request("stub-model", null));
        assertThat(body("/r-pinned/v1/chat/completions").get("temperature").asDouble()).isEqualTo(1.0);
        provider.stream(request("stub-model", null)).collectList().block(Duration.ofSeconds(10));
        assertThat(body("/r-pinned/v1/chat/completions").get("temperature").asDouble()).isEqualTo(1.0);
    }

    // ── code-backed adapters, built by Spring AI's auto-configuration ──────────

    private ApplicationContextRunner codeBacked() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class,
                        HttpMessageConvertersAutoConfiguration.class, RestClientAutoConfiguration.class,
                        WebClientAutoConfiguration.class, SpringAiRetryAutoConfiguration.class,
                        ToolCallingAutoConfiguration.class, OpenAiChatAutoConfiguration.class,
                        AnthropicChatAutoConfiguration.class))
                .withUserConfiguration(ProviderTemperatureDefaultsConfig.class)
                .withPropertyValues("spring.ai.retry.max-attempts=1",
                        "spring.ai.openai.api-key=sk-test-not-a-key", "spring.ai.openai.base-url=" + host + "/oa",
                        "spring.ai.anthropic.api-key=test-not-a-key", "spring.ai.anthropic.base-url=" + host + "/an");
    }

    @Test
    @DisplayName("code-backed OpenAI and Anthropic, sync and stream: an omitted temperature is not sent")
    void codeBackedOmissionSendsNoTemperature() {
        codeBacked().run(ctx -> {
            OpenAiProvider openAi = new OpenAiProvider(ctx.getBean(OpenAiChatModel.class), new ProviderExceptionMapper(List.of()));
            openAi.complete(request("gpt-test", null));
            JsonNode sync = body("/oa/v1/chat/completions");
            assertThat(sync.has("temperature")).as("openai sync: " + sync).isFalse();
            assertThat(sync.get("model").asText()).isEqualTo("gpt-test");
            openAi.stream(request("gpt-test", null)).collectList().block(Duration.ofSeconds(10));
            JsonNode stream = body("/oa/v1/chat/completions");
            assertThat(stream.has("temperature")).as("openai stream: " + stream).isFalse();
            assertThat(stream.at("/stream_options/include_usage").asBoolean()).isTrue();

            AnthropicProvider anthropic = anthropic(ctx.getBean(AnthropicChatModel.class));
            anthropic.complete(request("claude-test", null));
            JsonNode aSync = body("/an/v1/messages");
            assertThat(aSync.has("temperature")).as("anthropic sync: " + aSync).isFalse();
            assertThat(aSync.get("model").asText()).isEqualTo("claude-test");
            assertThat(aSync.get("max_tokens").asInt()).isEqualTo(64);
            anthropic.stream(request("claude-test", null)).collectList().block(Duration.ofSeconds(10));
            JsonNode aStream = body("/an/v1/messages");
            assertThat(aStream.has("temperature")).as("anthropic stream: " + aStream).isFalse();
            assertThat(aStream.get("stream").asBoolean()).isTrue();
        });
    }

    @Test
    @DisplayName("code-backed: explicit 0 and 0.9 are sent exactly")
    void codeBackedExplicitValuesAreSentAsGiven() {
        codeBacked().run(ctx -> {
            OpenAiProvider openAi = new OpenAiProvider(ctx.getBean(OpenAiChatModel.class), new ProviderExceptionMapper(List.of()));
            openAi.complete(request("gpt-test", 0.0));
            assertThat(body("/oa/v1/chat/completions").get("temperature").asDouble()).isEqualTo(0.0);
            openAi.stream(request("gpt-test", 0.9)).collectList().block(Duration.ofSeconds(10));
            assertThat(body("/oa/v1/chat/completions").get("temperature").asDouble()).isEqualTo(0.9);
            AnthropicProvider anthropic = anthropic(ctx.getBean(AnthropicChatModel.class));
            anthropic.complete(request("claude-test", 0.0));
            assertThat(body("/an/v1/messages").get("temperature").asDouble()).isEqualTo(0.0);
            anthropic.stream(request("claude-test", 0.9)).collectList().block(Duration.ofSeconds(10));
            assertThat(body("/an/v1/messages").get("temperature").asDouble()).isEqualTo(0.9);
        });
    }

    @Test
    @DisplayName("code-backed: an explicitly configured operator default applies to omission and yields to the caller")
    void codeBackedConfiguredDefaultIsKept() {
        codeBacked().withPropertyValues("spring.ai.openai.chat.options.temperature=0.3",
                "spring.ai.anthropic.chat.options.temperature=0.4").run(ctx -> {
            OpenAiProvider openAi = new OpenAiProvider(ctx.getBean(OpenAiChatModel.class), new ProviderExceptionMapper(List.of()));
            openAi.complete(request("gpt-test", null));
            assertThat(body("/oa/v1/chat/completions").get("temperature").asDouble()).isEqualTo(0.3);
            openAi.complete(request("gpt-test", 0.9));
            assertThat(body("/oa/v1/chat/completions").get("temperature").asDouble()).isEqualTo(0.9);
            AnthropicProvider anthropic = anthropic(ctx.getBean(AnthropicChatModel.class));
            anthropic.complete(request("claude-test", null));
            assertThat(body("/an/v1/messages").get("temperature").asDouble()).isEqualTo(0.4);
            anthropic.complete(request("claude-test", 0.0));
            assertThat(body("/an/v1/messages").get("temperature").asDouble()).isEqualTo(0.0);
        });
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private static AnthropicProvider anthropic(AnthropicChatModel model) {
        TokenEstimator estimator = mock(TokenEstimator.class);
        when(estimator.defaultOutputTokens()).thenReturn(4096);
        return new AnthropicProvider(model, new ProviderExceptionMapper(List.of()), estimator);
    }

    private OpenAiCompatibleProvider row(String name, Map<String, Object> quirks) {
        RegistrySnapshot.ProviderEntry entry = new RegistrySnapshot.ProviderEntry(
                name, "openai_compatible", host + "/" + name, quirks, Map.of(), 10_000, true, "env:HOME", true);
        RegistrySnapshot snap = new RegistrySnapshot(1L,
                Map.of("stub-model", new RegistrySnapshot.ModelEntry(name, "stub-model",
                        null, null, null, null, Map.of(), null, null, List.of())),
                Map.of(), Map.of(), Map.of(name, entry));
        when(registry.snapshot()).thenReturn(snap);
        return new OpenAiCompatibleProvider(name, registry, cache, new ProviderExceptionMapper(List.of()));
    }

    private static ChatCompletionRequest request(String model, Double temperature) {
        return new ChatCompletionRequest(model, List.of(new ChatMessage("user", "ping")), 64, temperature, false);
    }

    private static JsonNode body(String path) throws IOException {
        String raw = bodies.remove(path);
        assertThat(raw).as("a request reached " + path).isNotNull();
        return JSON.readTree(raw);
    }

    private static void handle(HttpExchange exchange) throws IOException {
        String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String path = exchange.getRequestURI().getPath();
        bodies.put(path, requestBody);
        boolean streaming = requestBody.contains("\"stream\":true");
        boolean anthropic = path.endsWith("/v1/messages");
        if (streaming) {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                if (anthropic) {
                    sse(out, "message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"type\":\"message\","
                            + "\"role\":\"assistant\",\"model\":\"claude-test\",\"content\":[],\"stop_reason\":null,"
                            + "\"stop_sequence\":null,\"usage\":{\"input_tokens\":3,\"output_tokens\":1}}}");
                    sse(out, "content_block_start", "{\"type\":\"content_block_start\",\"index\":0,"
                            + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}");
                    sse(out, "content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,"
                            + "\"delta\":{\"type\":\"text_delta\",\"text\":\"pong\"}}");
                    sse(out, "content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}");
                    sse(out, "message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\","
                            + "\"stop_sequence\":null},\"usage\":{\"output_tokens\":2}}");
                    sse(out, "message_stop", "{\"type\":\"message_stop\"}");
                } else {
                    sse(out, null, "{\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\","
                            + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"pong\"},"
                            + "\"finish_reason\":null}]}");
                    sse(out, null, "{\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\","
                            + "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}],"
                            + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}}");
                    sse(out, null, "[DONE]");
                }
            }
        } else {
            String json = anthropic
                    ? "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"claude-test\","
                      + "\"content\":[{\"type\":\"text\",\"text\":\"pong\"}],\"stop_reason\":\"end_turn\","
                      + "\"stop_sequence\":null,\"usage\":{\"input_tokens\":3,\"output_tokens\":2}}"
                    : "{\"id\":\"chatcmpl-1\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"m\","
                      + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"pong\"},"
                      + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}}";
            byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        }
    }

    private static void sse(OutputStream out, String event, String data) throws IOException {
        out.write(((event == null ? "" : "event: " + event + "\n") + "data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
