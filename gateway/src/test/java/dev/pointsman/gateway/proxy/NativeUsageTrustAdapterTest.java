package dev.pointsman.gateway.proxy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.config.ProviderTemperatureDefaultsConfig;
import dev.pointsman.gateway.config.UpstreamRateLimitCaptureConfig;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.exception.strategy.AnthropicExceptionStrategy;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.model.anthropic.autoconfigure.AnthropicChatAutoConfiguration;
import org.springframework.ai.model.tool.autoconfigure.ToolCallingAutoConfiguration;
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
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Native usage trust (20 October 2026) through the REAL adapters and Spring AI 1.1.8 clients, on native bytes from
 * loopback stubs: the row-backed OpenAI-compatible adapter (both reasoning dialects, the cache hit/miss split) and the
 * code-backed Messages adapter (built by Spring AI's own auto-configuration with the gateway's client customizers).
 * The answer always survives; an untrusted usage reaches the gateway marked and conservatively reinterpreted; a trusted
 * one is exactly what the provider reported.
 */
class NativeUsageTrustAdapterTest {

    private static HttpServer stub;
    private static String host;
    private static AnthropicAnswerBlocksTest.NativeMessages messages;

    private final DynamicChatModelCache cache = new DynamicChatModelCache(new SimpleMeterRegistry());
    private final ModelRegistry registry = mock(ModelRegistry.class);

    private static final String ANSWER = "Working through it.\\nAnswer: 7";

    /** Per provider path: the native sync usage JSON its stub answers with (also used for the final SSE chunk). */
    private static final Map<String, String> USAGE = Map.of(
            "reasoning", "{\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":48,"
                    + "\"completion_tokens_details\":{\"reasoning_tokens\":13}}",
            "split", "{\"prompt_tokens\":40,\"completion_tokens\":38,\"total_tokens\":78,"
                    + "\"prompt_cache_hit_tokens\":0,\"prompt_cache_miss_tokens\":43}",
            "overflow", "{\"prompt_tokens\":3000000000,\"completion_tokens\":8,\"total_tokens\":3000000008}",
            "valid", "{\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":48}",
            "validsplit", "{\"prompt_tokens\":40,\"completion_tokens\":38,\"total_tokens\":78,"
                    + "\"prompt_cache_hit_tokens\":32,\"prompt_cache_miss_tokens\":8}",
            "excluded", "{\"prompt_tokens\":40,\"completion_tokens\":8,\"total_tokens\":61,"
                    + "\"completion_tokens_details\":{\"reasoning_tokens\":13}}",
            "zero", "{\"prompt_tokens\":0,\"completion_tokens\":0,\"total_tokens\":0}");

    @BeforeAll
    static void start() throws IOException {
        stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.createContext("/", NativeUsageTrustAdapterTest::handle);
        stub.start();
        host = "http://127.0.0.1:" + stub.getAddress().getPort();
        messages = new AnthropicAnswerBlocksTest.NativeMessages();
        String split = "{\"input_tokens\":40,\"output_tokens\":33,\"cache_creation_input_tokens\":3,"
                + "\"cache_creation\":{\"ephemeral_5m_input_tokens\":7,\"ephemeral_1h_input_tokens\":7}}";
        String validSplit = "{\"input_tokens\":40,\"output_tokens\":33,\"cache_creation_input_tokens\":14,"
                + "\"cache_creation\":{\"ephemeral_5m_input_tokens\":7,\"ephemeral_1h_input_tokens\":7}}";
        for (String[] f : new String[][] {{"msplit", split}, {"mvalid", validSplit}}) {
            messages.sync(f[0], "{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"model\":\"{{model}}\","
                    + "\"content\":[{\"type\":\"thinking\",\"thinking\":\"Fixture reasoning: 3 + 4.\",\"signature\":\"sig\"},"
                    + "{\"type\":\"text\",\"text\":\"" + ANSWER + "\"}],\"stop_reason\":\"end_turn\",\"stop_sequence\":null,"
                    + "\"usage\":" + f[1] + "}");
            // a NativeMessages script is either sync or stream per name: the stream twin is "<name>sse"
            messages.stream(f[0] + "sse", AnthropicAnswerBlocksTest.Ending.CLEAN,
                    new String[] {"message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"type\":\"message\","
                            + "\"role\":\"assistant\",\"model\":\"{{model}}\",\"content\":[],\"stop_reason\":null,"
                            + "\"stop_sequence\":null,\"usage\":" + f[1].replace("\"output_tokens\":33", "\"output_tokens\":1") + "}}"},
                    new String[] {"content_block_start", "{\"type\":\"content_block_start\",\"index\":0,"
                            + "\"content_block\":{\"type\":\"text\",\"text\":\"\"}}"},
                    new String[] {"content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,"
                            + "\"delta\":{\"type\":\"text_delta\",\"text\":\"" + ANSWER + "\"}}"},
                    new String[] {"content_block_stop", "{\"type\":\"content_block_stop\",\"index\":0}"},
                    new String[] {"message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\","
                            + "\"stop_sequence\":null},\"usage\":{\"output_tokens\":33}}"},
                    new String[] {"message_stop", "{\"type\":\"message_stop\"}"});
        }
    }

    @AfterAll
    static void stop() {
        stub.stop(0);
        messages.close();
    }

    @AfterEach
    void cleanUp() {
        cache.shutdown();
    }

    // ── the row-backed OpenAI-compatible adapter ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("U01 sync: reasoning inside a smaller completion reaches the gateway marked, the answer intact")
    void reasoningContradictionSync() {
        ChatCompletionResponse r = row("reasoning", Map.of()).complete(request());
        assertThat(r.choices().get(0).message().content()).isEqualTo("Working through it.\nAnswer: 7");
        assertUntrusted(r.usage(), "reasoning_exceeds_completion", 40, 21);
    }

    @Test
    @DisplayName("U01 SSE: the final chunk's usage is marked, every delta intact")
    void reasoningContradictionStream() {
        List<ChatChunk> chunks = row("reasoning", Map.of()).stream(request()).collectList().block(Duration.ofSeconds(10));
        assertThat(text(chunks)).isEqualTo("Working through it.\nAnswer: 7");
        assertUntrusted(finalUsage(chunks), "reasoning_exceeds_completion", 40, 21);
    }

    @Test
    @DisplayName("U02 sync + SSE: a cache split larger than the prompt is marked and booked as 43 uncached")
    void cacheSplitContradiction() {
        OpenAiCompatibleProvider p = row("split", Map.of());
        assertUntrusted(p.complete(request()).usage(), "cache_split_mismatch", 43, 38);
        assertUntrusted(finalUsage(p.stream(request()).collectList().block(Duration.ofSeconds(10))),
                "cache_split_mismatch", 43, 38);
    }

    @Test
    @DisplayName("U05: an out-of-int count no longer destroys a valid answer; the usage is marked instead")
    void anOverflowingCountKeepsTheAnswer() {
        ChatCompletionResponse r = row("overflow", Map.of()).complete(request());
        assertThat(r.choices().get(0).message().content()).isEqualTo("Working through it.\nAnswer: 7");
        assertThat(r.usage().unverified()).startsWith("count_overflow");
        assertThat(r.usage().estimated()).isTrue();
    }

    @ParameterizedTest(name = "U04 valid {0}: forwarded exactly, never marked")
    @ValueSource(strings = {"valid", "validsplit", "zero"})
    void validUsageIsTheProvidersOwn(String fixture) {
        OpenAiCompatibleProvider p = row(fixture, Map.of());
        Usage sync = p.complete(request()).usage();
        Usage sse = finalUsage(p.stream(request()).collectList().block(Duration.ofSeconds(10)));
        for (Usage u : java.util.Arrays.asList(sync, sse)) {
            if (u == null) {
                assertThat(fixture).as("only the explicit zero has no usage chunk on a stream (zero total)").isEqualTo("zero");
                continue;
            }
            assertThat(u.unverified()).isNull();
            assertThat(u.estimated()).isNull();
        }
        assertThat(sync.unverified()).isNull();
        if (!"zero".equals(fixture)) {
            assertThat(sync.promptTokens()).isEqualTo(40);
        }
    }

    @Test
    @DisplayName("U04: the excluded-reasoning dialect's own arithmetic is trusted and folded exactly as before")
    void theExcludedDialectIsTrusted() {
        Usage u = row("excluded", Map.of("reasoningTokens", "excluded_from_completion")).complete(request()).usage();
        assertThat(u.unverified()).isNull();
        assertThat(u.completionTokens()).isEqualTo(21);
        assertThat(u.totalTokens()).isEqualTo(61);
    }

    // ── the code-backed Messages adapter ─────────────────────────────────────────────────────────────────

    @ParameterizedTest(name = "U03 {0}: cache creation 3 with 7 + 7 parts is marked; PB1 text unchanged")
    @ValueSource(strings = {"claude-haiku-5-5", "claude-sonnet-5-5"})
    void cacheCreationContradiction(String model) {
        sdk(provider -> {
            ChatCompletionResponse r = provider.complete(messagesRequest("msplit", model));
            assertThat(r.choices().get(0).message().content()).isEqualTo("Working through it.\nAnswer: 7");
            assertThat(r.usage().unverified()).startsWith("cache_creation_split_mismatch");
            assertThat(r.usage().estimated()).isTrue();
            assertThat(r.usage().cacheWriteTokens()).isEqualTo(14);
            List<ChatChunk> chunks = provider.stream(messagesRequest("msplitsse", model)).collectList().block(Duration.ofSeconds(10));
            assertThat(text(chunks)).isEqualTo("Working through it.\nAnswer: 7");
            Usage streamed = finalUsage(chunks);
            assertThat(streamed.unverified()).startsWith("cache_creation_split_mismatch");
            assertThat(streamed.estimated()).isTrue();
        });
    }

    @Test
    @DisplayName("U04: a Messages cache-creation split that sums is trusted, sync and SSE")
    void aConsistentCacheCreationSplitIsTrusted() {
        sdk(provider -> {
            Usage sync = provider.complete(messagesRequest("mvalid", "claude-haiku-5-5")).usage();
            assertThat(sync.unverified()).isNull();
            assertThat(sync.cacheWriteTokens()).isEqualTo(14);
            Usage sse = finalUsage(provider.stream(messagesRequest("mvalidsse", "claude-haiku-5-5")).collectList()
                    .block(Duration.ofSeconds(10)));
            assertThat(sse.unverified()).isNull();
        });
    }

    // ── fixtures ─────────────────────────────────────────────────────────────────────────────────────────

    private static void assertUntrusted(Usage u, String code, int prompt, int completion) {
        assertThat(u).isNotNull();
        assertThat(u.unverified()).startsWith(code);
        assertThat(u.estimated()).as("an untrusted usage is never a provider report").isTrue();
        assertThat(u.promptTokens()).isEqualTo(prompt);
        assertThat(u.completionTokens()).isEqualTo(completion);
    }

    private static String text(List<ChatChunk> chunks) {
        StringBuilder sb = new StringBuilder();
        for (ChatChunk c : chunks) {
            String t = c.choices().isEmpty() ? null : c.choices().get(0).delta().content();
            if (t != null) sb.append(t);
        }
        return sb.toString();
    }

    private static Usage finalUsage(List<ChatChunk> chunks) {
        Usage last = null;
        for (ChatChunk c : chunks) {
            if (c.usage() != null) last = c.usage();
        }
        return last;
    }

    private OpenAiCompatibleProvider row(String fixture, Map<String, Object> quirks) {
        java.util.Map<String, Object> q = new java.util.HashMap<>(quirks);
        q.put("streamUsage", "stream_options");
        RegistrySnapshot.ProviderEntry row = new RegistrySnapshot.ProviderEntry(
                fixture, "openai_compatible", host + "/" + fixture, q, Map.of(), 10_000, true, "env:HOME", true);
        RegistrySnapshot snap = new RegistrySnapshot(1L,
                Map.of("stub-model", new RegistrySnapshot.ModelEntry(fixture, "stub-model",
                        null, null, null, null, Map.of(), null, null, List.of())),
                Map.of(), Map.of(), Map.of(fixture, row));
        when(registry.snapshot()).thenReturn(snap);
        return new OpenAiCompatibleProvider(fixture, registry, cache, new ProviderExceptionMapper(List.of()));
    }

    private static ChatCompletionRequest request() {
        return new ChatCompletionRequest("stub-model", List.of(new ChatMessage("user", "ping")), 64, null, false);
    }

    private static ChatCompletionRequest messagesRequest(String fixture, String model) {
        return new ChatCompletionRequest(model, List.of(new ChatMessage("user", "fixture=" + fixture)), 64, null, false);
    }

    private static void sdk(Consumer<AnthropicProvider> body) {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class,
                        HttpMessageConvertersAutoConfiguration.class, RestClientAutoConfiguration.class,
                        WebClientAutoConfiguration.class, SpringAiRetryAutoConfiguration.class,
                        ToolCallingAutoConfiguration.class, AnthropicChatAutoConfiguration.class))
                // the gateway's own client customizers: the native usage capture reaches the code-backed client here
                .withUserConfiguration(ProviderTemperatureDefaultsConfig.class, UpstreamRateLimitCaptureConfig.class)
                .withPropertyValues("spring.ai.retry.max-attempts=1",
                        "spring.ai.anthropic.api-key=sentinel-not-a-key",
                        "spring.ai.anthropic.base-url=" + messages.baseUrl())
                .run(ctx -> body.accept(new AnthropicProvider(ctx.getBean(AnthropicChatModel.class),
                        new ProviderExceptionMapper(List.of(new AnthropicExceptionStrategy())), new TokenEstimator(64))));
    }

    private static void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String fixture = path.split("/")[1];
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String usage = USAGE.get(fixture);
        if (body.contains("\"stream\":true")) {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                sse(out, "{\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"stub-model\","
                        + "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Working through it.\\n\"},"
                        + "\"finish_reason\":null}]}");
                sse(out, "{\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"stub-model\","
                        + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Answer: 7\"},\"finish_reason\":\"stop\"}],\"usage\":null}");
                sse(out, "{\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"stub-model\","
                        + "\"choices\":[],\"usage\":" + usage + "}");
                sse(out, "[DONE]");
            }
            return;
        }
        byte[] bytes = ("{\"id\":\"chatcmpl-1\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"stub-model\","
                + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"" + ANSWER + "\"},"
                + "\"finish_reason\":\"stop\"}],\"usage\":" + usage + "}").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static void sse(OutputStream out, String data) throws IOException {
        out.write(("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
