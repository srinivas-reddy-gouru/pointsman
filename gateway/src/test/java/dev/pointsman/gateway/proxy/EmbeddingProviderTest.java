package dev.pointsman.gateway.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.EmbeddingsRequest;
import dev.pointsman.gateway.api.dto.EmbeddingsResponse;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.EmbeddingProvider;
import dev.pointsman.gateway.routing.LlmProvider;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.ollama.OllamaEmbeddingModel;
import org.springframework.ai.ollama.api.OllamaApi;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.retry.support.RetryTemplate;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The embeddings verb, proven against an in-JVM loopback stub through a REAL HTTP hop, in the
 * idiom {@link OpenAiCompatibleProviderTest} established: the wire truth is what the stub saw
 * and what came back, never a mocked Spring AI object.
 *
 * <p>Three adapters carry the verb (OpenAI, the OpenAI-compatible row adapter, Ollama); the
 * fourth does not, and that absence is pinned at the TYPE level - the whole reason
 * {@link EmbeddingProvider} is a separate interface. The load-bearing pin is the usage ruling:
 * a provider that SAID zero and a provider that said NOTHING must come out distinguishable, or a
 * silent provider prices its calls at nothing.
 */
class EmbeddingProviderTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static HttpServer stub;
    private static String baseUrl;
    /** Per-path canned response body; tests set it before calling. */
    private static final Map<String, String> responses = new ConcurrentHashMap<>();
    private static final AtomicReference<String> lastPath = new AtomicReference<>();
    private static final AtomicReference<String> lastBody = new AtomicReference<>();
    private static final AtomicReference<Map<String, List<String>>> lastHeaders = new AtomicReference<>();

    private static final String OPENAI_TWO_VECTORS_OUT_OF_ORDER = """
            {"object":"list","model":"stub-embed",
             "data":[{"object":"embedding","index":1,"embedding":[0.5,0.6]},
                     {"object":"embedding","index":0,"embedding":[0.1,0.2]}],
             "usage":{"prompt_tokens":7,"total_tokens":7}}
            """;
    private static final String OPENAI_ONE_VECTOR_NO_USAGE = """
            {"object":"list","model":"stub-embed",
             "data":[{"object":"embedding","index":0,"embedding":[0.1,0.2]}]}
            """;
    private static final String OPENAI_ONE_VECTOR_ZERO_USAGE = """
            {"object":"list","model":"stub-embed",
             "data":[{"object":"embedding","index":0,"embedding":[0.1,0.2]}],
             "usage":{"prompt_tokens":0,"total_tokens":0}}
            """;
    private static final String CHAT_COMPLETION = """
            {"id":"chatcmpl-stub","object":"chat.completion","created":1720000000,
             "model":"stub-model","choices":[{"index":0,
               "message":{"role":"assistant","content":"hello"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":7,"completion_tokens":5,"total_tokens":12}}
            """;

    @BeforeAll
    static void startStub() throws IOException {
        stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        for (String path : List.of("/v1/embeddings", "/api/embed", "/v1/chat/completions")) {
            stub.createContext(path, exchange -> {
                lastPath.set(path);
                lastHeaders.set(Map.copyOf(exchange.getRequestHeaders()));
                lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] body = responses.getOrDefault(path, "{}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
        }
        stub.start();
        baseUrl = "http://127.0.0.1:" + stub.getAddress().getPort();
    }

    @AfterAll
    static void stopStub() {
        stub.stop(0);
    }

    @BeforeEach
    void reset() {
        responses.clear();
        lastBody.set(null);
        lastPath.set(null);
    }

    // ── fixtures ───────────────────────────────────────────────────────────────

    private static final ProviderExceptionMapper MAPPER = new ProviderExceptionMapper(List.of());

    private static OpenAiProvider openAi() {
        OpenAiApi api = OpenAiApi.builder().baseUrl(baseUrl).apiKey("test-key").build();
        OpenAiEmbeddingModel model = new OpenAiEmbeddingModel(api, MetadataMode.EMBED,
                OpenAiEmbeddingOptions.builder().build(),
                RetryTemplate.builder().maxAttempts(1).build(), ObservationRegistry.NOOP);
        return new OpenAiProvider(null, MAPPER, model);
    }

    private static OllamaProvider ollama() {
        OllamaApi api = OllamaApi.builder().baseUrl(baseUrl).build();
        return new OllamaProvider(null, MAPPER, OllamaEmbeddingModel.builder().ollamaApi(api).build());
    }

    private static EmbeddingsRequest request(String model, JsonNode input, Integer dimensions, String user) {
        return new EmbeddingsRequest(model, input, null, dimensions, user);
    }

    private static JsonNode text(String s) {
        return JSON.getNodeFactory().textNode(s);
    }

    private static JsonNode texts(String... s) {
        var array = JSON.createArrayNode();
        for (String each : s) {
            array.add(each);
        }
        return array;
    }

    private static JsonNode wire() throws IOException {
        return JSON.readTree(lastBody.get());
    }

    // ── the request body ───────────────────────────────────────────────────────

    @Test
    @DisplayName("a single-string input goes to the provider as a one-element array, floats requested")
    void aSingleStringInputBecomesAOneElementArray() throws IOException {
        responses.put("/v1/embeddings", OPENAI_ONE_VECTOR_NO_USAGE);

        openAi().embed(request("stub-embed", text("hello"), null, null));

        JsonNode body = wire();
        assertThat(lastPath.get()).isEqualTo("/v1/embeddings");
        assertThat(body.get("model").asText()).isEqualTo("stub-embed");
        assertThat(body.get("input").isArray()).isTrue();
        assertThat(body.get("input")).extracting(JsonNode::asText).containsExactly("hello");
        assertThat(body.get("encoding_format").asText())
                .as("the adapter always asks for floats; base64 is the endpoint's rendering")
                .isEqualTo("float");
        assertThat(body.has("dimensions")).as("absent when the caller did not set it").isFalse();
        assertThat(body.has("user")).as("absent when the caller did not set it").isFalse();
    }

    @Test
    @DisplayName("a list input keeps its order, and dimensions and user pass through when set")
    void aListInputKeepsOrderAndPassesDimensionsAndUser() throws IOException {
        responses.put("/v1/embeddings", OPENAI_TWO_VECTORS_OUT_OF_ORDER);

        openAi().embed(request("stub-embed", texts("first", "second"), 256, "tenant-42"));

        JsonNode body = wire();
        assertThat(body.get("input")).extracting(JsonNode::asText).containsExactly("first", "second");
        assertThat(body.get("dimensions").asInt()).isEqualTo(256);
        assertThat(body.get("user").asText()).isEqualTo("tenant-42");
    }

    @Test
    @DisplayName("a token-array input is refused at the DTO, not forwarded")
    void aTokenArrayInputIsRefused() {
        var tokens = JSON.createArrayNode().add(1).add(2).add(3);

        assertThatThrownBy(() -> request("stub-embed", tokens, null, null).inputs())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("token arrays");
        assertThat(request("m", texts(), null, null).isBatch()).isTrue();
        assertThat(request("m", text("x"), null, null).isBatch()).isFalse();
    }

    // ── the response ───────────────────────────────────────────────────────────

    @Test
    @DisplayName("the response maps to vectors in INDEX order, whatever order the provider answered in")
    void theResponseMapsToVectorsInIndexOrder() {
        responses.put("/v1/embeddings", OPENAI_TWO_VECTORS_OUT_OF_ORDER);

        EmbeddingsResponse response = openAi().embed(request("stub-embed", texts("first", "second"), null, null));

        assertThat(response.object()).isEqualTo("list");
        assertThat(response.model()).isEqualTo("stub-embed");
        assertThat(response.data()).hasSize(2);
        assertThat(response.data().get(0).index()).isZero();
        assertThat(response.data().get(0).embedding()).containsExactly(0.1f, 0.2f);
        assertThat(response.data().get(1).index()).isEqualTo(1);
        assertThat(response.data().get(1).embedding()).containsExactly(0.5f, 0.6f);
        assertThat(response.data().get(0).object()).isEqualTo("embedding");
    }

    @Test
    @DisplayName("usage maps to prompt tokens with a completion count that is a REAL zero")
    void usageMapsToPromptTokensWithAZeroCompletionCount() {
        responses.put("/v1/embeddings", OPENAI_TWO_VECTORS_OUT_OF_ORDER);

        EmbeddingsResponse response = openAi().embed(request("stub-embed", texts("a", "b"), null, null));

        assertThat(response.usage()).isEqualTo(new Usage(7, 0, 7));
    }

    @Test
    @DisplayName("no usage object yields a NULL usage; a usage of zeros yields Usage(0,0,0) - and they differ")
    void aResponseWithoutUsageYieldsNullNotZero() {
        responses.put("/v1/embeddings", OPENAI_ONE_VECTOR_NO_USAGE);
        EmbeddingsResponse silent = openAi().embed(request("stub-embed", text("x"), null, null));

        responses.put("/v1/embeddings", OPENAI_ONE_VECTOR_ZERO_USAGE);
        EmbeddingsResponse saidZero = openAi().embed(request("stub-embed", text("x"), null, null));

        assertThat(silent.usage())
                .as("the provider said NOTHING: the chat path's null, never a fabricated zero that "
                        + "would price the call at nothing and pass a budget silently")
                .isNull();
        assertThat(saidZero.usage())
                .as("the provider SAID zero: a reported number, kept")
                .isEqualTo(new Usage(0, 0, 0));
        assertThat(silent.usage()).isNotEqualTo(saidZero.usage());
        // The structural discriminator, pinned at the mapper: Spring AI's OpenAI dialect marks
        // "no usage on the wire" with EmptyUsage and wraps a reported record in DefaultUsage.
        assertThat(EmbeddingDtoMapper.usageOf(new EmptyUsage())).isNull();
        assertThat(EmbeddingDtoMapper.usageOf(new DefaultUsage(0, 0, 0, new Object())))
                .isEqualTo(new Usage(0, 0, 0));
        assertThat(EmbeddingDtoMapper.usageOf(null)).isNull();
    }

    // ── the row adapter: one entry, both verbs ─────────────────────────────────

    @Test
    @DisplayName("a provider row embeds through the SAME cache entry that serves its chat, credential on the wire")
    void aProviderRowEmbedsThroughTheSameEntryAsChat() {
        DynamicChatModelCache cache = new DynamicChatModelCache(new SimpleMeterRegistry());
        try {
            ModelRegistry registry = mock(ModelRegistry.class);
            RegistrySnapshot.ProviderEntry row = new RegistrySnapshot.ProviderEntry(
                    "stub-vendor", "openai_compatible", baseUrl,
                    Map.of(), Map.of("X-Vendor-Tenant", "acme"), 10_000, true, "env:HOME", true);
            when(registry.snapshot()).thenReturn(new RegistrySnapshot(1L, Map.of(), Map.of(), Map.of(),
                    Map.of("stub-vendor", row)));
            OpenAiCompatibleProvider provider = new OpenAiCompatibleProvider(
                    "stub-vendor", registry, cache, MAPPER);

            responses.put("/v1/chat/completions", CHAT_COMPLETION);
            provider.complete(new ChatCompletionRequest("stub-model",
                    List.of(new ChatMessage("user", "hi")), null, null, false));
            responses.put("/v1/embeddings", OPENAI_TWO_VECTORS_OUT_OF_ORDER);
            EmbeddingsResponse response = provider.embed(request("stub-embed", texts("a", "b"), null, null));

            assertThat(response.data()).hasSize(2);
            assertThat(response.usage()).isEqualTo(new Usage(7, 0, 7));
            assertThat(lastHeaders.get().get("Authorization"))
                    .as("the row's resolved credential rides the embeddings call too")
                    .containsExactly("Bearer " + System.getenv("HOME"));
            assertThat(lastHeaders.get().get("X-vendor-tenant")).containsExactly("acme");
            assertThat(cache.size())
                    .as("both verbs share ONE entry - no second connection stack, no second cache")
                    .isEqualTo(1);
            assertThat(cache.entryFor("stub-vendor").embeddingModel()).isNotNull();
        } finally {
            cache.shutdown();
        }
    }

    // ── the Ollama dialect ─────────────────────────────────────────────────────

    @Test
    @DisplayName("Ollama embeds over /api/embed; a reported prompt_eval_count maps, an absent one reads as null")
    void ollamaEmbedsOverApiEmbed() throws IOException {
        responses.put("/api/embed", """
                {"model":"nomic-embed-text","embeddings":[[0.1,0.2],[0.3,0.4]],"prompt_eval_count":5}
                """);
        EmbeddingsResponse counted = ollama().embed(request("nomic-embed-text", texts("a", "b"), 256, "u"));

        assertThat(lastPath.get()).isEqualTo("/api/embed");
        JsonNode body = wire();
        assertThat(body.get("model").asText()).isEqualTo("nomic-embed-text");
        assertThat(body.get("input")).extracting(JsonNode::asText).containsExactly("a", "b");
        assertThat(body.has("dimensions")).as("no such field on Ollama's wire: dropped, not invented").isFalse();
        assertThat(counted.data()).hasSize(2);
        assertThat(counted.data().get(1).embedding()).containsExactly(0.3f, 0.4f);
        assertThat(counted.usage()).isEqualTo(new Usage(5, 0, 5));

        responses.put("/api/embed", """
                {"model":"nomic-embed-text","embeddings":[[0.1,0.2]]}
                """);
        EmbeddingsResponse silent = ollama().embed(request("nomic-embed-text", text("a"), null, null));
        assertThat(silent.usage())
                .as("Spring AI coalesces an absent prompt_eval_count to zero with no native record; "
                        + "the mapper reads that as 'nothing reported', never as free")
                .isNull();
    }

    // ── the type-level pin ─────────────────────────────────────────────────────

    @Test
    @DisplayName("the Anthropic adapter is NOT an EmbeddingProvider; the other three are")
    void anthropicIsNotAnEmbeddingProvider() {
        assertThat(EmbeddingProvider.class.isAssignableFrom(AnthropicProvider.class))
                .as("the absence is a type fact: an instanceof check refuses it, no method throws")
                .isFalse();
        assertThat(EmbeddingProvider.class.isAssignableFrom(OpenAiProvider.class)).isTrue();
        assertThat(EmbeddingProvider.class.isAssignableFrom(OpenAiCompatibleProvider.class)).isTrue();
        assertThat(EmbeddingProvider.class.isAssignableFrom(OllamaProvider.class)).isTrue();
        assertThat(LlmProvider.class.getMethods())
                .as("the chat interface did not grow an embeddings method")
                .noneMatch(m -> m.getName().equals("embed"));
    }
}
