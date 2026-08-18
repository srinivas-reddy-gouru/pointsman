package dev.pointsman.gateway.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.ContentPart;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * THE LAST ACCEPTS-BUT-DOES-NOT-HONOUR GAP ON THE DATA PLANE.
 *
 * <p>The router has always read {@code hasImage()} and routed an image request to a vision-capable
 * model. The mapper then built {@code new UserMessage(content)} and dropped the image parts, so
 * the provider received TEXT ONLY — and the model answered a question about a picture it had never
 * been shown. Accepted, routed correctly, and silently not honoured: the same shape the tool arc
 * spent seven commits removing, and the reason a wire assertion is worth more here than a unit one.
 *
 * <p>Read off the wire against the in-JVM loopback stub, the idiom from {@link QuirkWireTest}.
 */
class ImageProxyingTest {

    private static HttpServer stub;
    private static String host;
    private static final Map<String, String> capturedBodies = new ConcurrentHashMap<>();
    private static final ObjectMapper JSON = new ObjectMapper();

    private final DynamicChatModelCache cache = new DynamicChatModelCache(new SimpleMeterRegistry());
    private final ModelRegistry registry = mock(ModelRegistry.class);

    @BeforeAll
    static void startStub() throws IOException {
        stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.createContext("/", ImageProxyingTest::handle);
        stub.start();
        host = "http://127.0.0.1:" + stub.getAddress().getPort();
    }

    @AfterAll
    static void stopStub() {
        stub.stop(0);
    }

    @BeforeEach
    void reset() {
        capturedBodies.clear();
    }

    @AfterEach
    void cleanUp() {
        cache.shutdown();
    }

    private static ChatCompletionRequest imageRequest(String url) {
        ChatMessage message = new ChatMessage("user", "what is in this picture?",
                List.of(ContentPart.text("what is in this picture?"), ContentPart.image(url)));
        return new ChatCompletionRequest("stub-model", List.of(message), 64, null, Boolean.FALSE);
    }

    @Test
    @DisplayName("an image reaches the provider at all - it used to be dropped entirely")
    void theImageReachesTheProvider() throws Exception {
        providerWith("i-one").complete(imageRequest("https://example.test/cat.png"));

        JsonNode content = JSON.readTree(capturedBodies.get("/i-one/v1/chat/completions"))
                .at("/messages/0/content");
        assertThat(content.isArray())
                .as("multimodal content must serialise as the OpenAI parts ARRAY; a plain string "
                        + "means the image was dropped and the model is answering blind")
                .isTrue();
        assertThat(content.toString()).contains("image_url");
    }

    @Test
    @DisplayName("an https URL crosses VERBATIM - the gateway never fetches or re-encodes it")
    void aUrlIsForwardedUntouched() throws Exception {
        providerWith("i-url").complete(imageRequest("https://example.test/cat.png?v=2"));

        JsonNode content = JSON.readTree(capturedBodies.get("/i-url/v1/chat/completions"))
                .at("/messages/0/content");
        assertThat(content.toString())
                .as("fetching the caller's image server-side would make the gateway an SSRF "
                        + "instrument; the link is passed on, not dereferenced")
                .contains("https://example.test/cat.png?v=2");
    }

    @Test
    @DisplayName("a data: URI stays inline and is not re-encoded")
    void aDataUriSurvivesIntact() throws Exception {
        String dataUri = "data:image/jpeg;base64,/9j/4AAQSkZJRgABAQAAAQ";
        providerWith("i-data").complete(imageRequest(dataUri));

        assertThat(JSON.readTree(capturedBodies.get("/i-data/v1/chat/completions"))
                .at("/messages/0/content").toString())
                .as("already-encoded bytes must not be decoded and re-encoded on the way through")
                .contains(dataUri);
    }

    @Test
    @DisplayName("the text part still travels alongside the image")
    void theTextSurvivesToo() throws Exception {
        providerWith("i-text").complete(imageRequest("https://example.test/cat.png"));

        assertThat(JSON.readTree(capturedBodies.get("/i-text/v1/chat/completions"))
                .at("/messages/0/content").toString())
                .as("an image request is usually a QUESTION about the image - losing the question "
                        + "is as broken as losing the picture")
                .contains("what is in this picture?");
    }

    @Test
    @DisplayName("a text-only message is unchanged - still a plain string, not a one-part array")
    void textOnlyMessagesAreUnaffected() throws Exception {
        ChatCompletionRequest plain = new ChatCompletionRequest("stub-model",
                List.of(new ChatMessage("user", "no picture here")), 64, null, Boolean.FALSE);
        providerWith("i-plain").complete(plain);

        JsonNode content = JSON.readTree(capturedBodies.get("/i-plain/v1/chat/completions"))
                .at("/messages/0/content");
        assertThat(content.isTextual())
                .as("ordinary traffic must keep the exact shape it had before this change")
                .isTrue();
        assertThat(content.asText()).isEqualTo("no picture here");
    }

    private OpenAiCompatibleProvider providerWith(String name) {
        RegistrySnapshot.ProviderEntry row = new RegistrySnapshot.ProviderEntry(
                name, "openai_compatible", host + "/" + name,
                Map.of(), Map.of(), 10_000, true, "env:HOME", true);
        RegistrySnapshot snap = new RegistrySnapshot(1L,
                Map.of("stub-model", new RegistrySnapshot.ModelEntry(name, "stub-model",
                        null, null, null, null, Map.of(), null, null, List.of())),
                Map.of(), List.of(), Map.of(), Map.of(name, row));
        when(registry.snapshot()).thenReturn(snap);
        return new OpenAiCompatibleProvider(name, registry, cache,
                new ProviderExceptionMapper(List.of()));
    }

    private static void handle(HttpExchange exchange) throws IOException {
        capturedBodies.put(exchange.getRequestURI().getPath(),
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        byte[] body = ("{\"id\":\"c\",\"object\":\"chat.completion\",\"created\":1,"
                + "\"model\":\"stub-model\",\"choices\":[{\"index\":0,\"message\":"
                + "{\"role\":\"assistant\",\"content\":\"a cat\"},\"finish_reason\":\"stop\"}],"
                + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}}")
                .getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }
}
