package dev.pointsman.gateway.proxy;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.FunctionDefinition;
import dev.pointsman.gateway.api.dto.ToolDefinition;
import dev.pointsman.gateway.exception.ProviderExceptionMapper;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * THE COST OF THE ASSEMBLED TOOL CALL, measured.
 *
 * <p>The ruling is that the gateway emits one assembled tool call rather than re-fragmenting: by
 * the time the mapper sees anything Spring AI has already buffered, so synthetic chunks would
 * imply a progressive delivery that never happened — four chunks arriving in one burst, at the
 * timing of the assembled call. A wire shape lying about its own timing is a worse defect than an
 * honest single chunk.
 *
 * <p>But the cost of that ruling is real and it is LATENCY, not shape. Against OpenAI directly a
 * client sees {@code function.name} immediately and arguments progressively, and some UIs render
 * "calling get_weather with…" as it streams. Through this gateway the client sees nothing until
 * the whole call is assembled. This class measures that.
 *
 * <h2>Why the assertion is an ORDERING, not a duration</h2>
 * <p>A wall-clock threshold would make this a timing-dependent test — the estate gate's section 3b
 * forces a double run for exactly that, and a flaky latency assertion is worse than no assertion.
 * The structural fact is deterministic and is what the assertion pins: the first tool-call chunk
 * cannot reach the client until AFTER the provider has sent its last one. The measured
 * milliseconds are printed for documentation rather than asserted.
 */
class ToolCallStreamLatencyTest {

    /** Deliberate spacing between the stub's SSE events, so buffering is observable. */
    private static final long CHUNK_GAP_MS = 60;

    private static HttpServer stub;
    private static String host;
    private static final AtomicLong lastChunkSentAt = new AtomicLong();
    private static final AtomicInteger chunksSent = new AtomicInteger();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private final DynamicChatModelCache cache = new DynamicChatModelCache(new SimpleMeterRegistry());
    private final ModelRegistry registry = mock(ModelRegistry.class);

    @BeforeAll
    static void startStub() throws IOException {
        stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.createContext("/", ToolCallStreamLatencyTest::handle);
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

    /**
     * ONE test, both measurements, after a warm-up — because the first version of this measured
     * 886 ms against 72 ms and that was mostly a lie: the tool case ran first and paid JVM warm-up
     * plus connection-pool setup that the text case then found already warm. A number destined for
     * documentation has to survive its own confounds.
     */
    @Test
    @DisplayName("MEASURED: the assembled-tool-call ruling costs time-to-first-token")
    void theAssemblyCostIsMeasured() {
        drain("l-warm", false);      // warm the JVM, the client and the connection pool
        drain("l-warm", true);

        long textTtft = drain("l-text", false);
        long textProviderDone = lastChunkSentAt.get() - startedAt.get();

        long toolTtft = drain("l-tool", true);
        long toolProviderDone = lastChunkSentAt.get() - startedAt.get();

        System.out.printf("%n  MEASURED (provider sends 4 chunks, %d ms apart)%n"
                        + "    text stream : TTFT %4d ms   (provider finished at %d ms)%n"
                        + "    tool stream : TTFT %4d ms   (provider finished at %d ms)%n"
                        + "    delta       : %4d ms%n%n",
                CHUNK_GAP_MS, textTtft, textProviderDone, toolTtft, toolProviderDone,
                toolTtft - textTtft);

        // Structural, not a threshold: text arrives before the provider has finished; the tool
        // call cannot. That ordering is deterministic; the milliseconds above are for prose.
        assertThat(textTtft)
                .as("a text delta reaches the client before the provider's last chunk")
                .isLessThan(textProviderDone);
        assertThat(toolTtft)
                .as("THE MEASURED COST OF THE NO-RE-FRAGMENTING RULING: nothing reaches the client "
                        + "until the provider's final tool-call chunk is sent and Spring AI has "
                        + "merged them, so a client cannot render 'calling get_weather...' early")
                .isGreaterThanOrEqualTo(toolProviderDone);
    }

    /** Streams once, returning time-to-first-chunk in ms. */
    private long drain(String name, boolean withTools) {
        firstAt.set(0);
        chunksSent.set(0);
        long start = System.currentTimeMillis();
        startedAt.set(start);
        providerWith(name).stream(request(withTools))
                .doOnNext(c -> firstAt.compareAndSet(0, System.currentTimeMillis()))
                .collectList().block(Duration.ofSeconds(10));
        return firstAt.get() - start;
    }

    private static final AtomicLong startedAt = new AtomicLong();

    private static final AtomicLong firstAt = new AtomicLong();

    private static ChatCompletionRequest request(boolean withTools) {
        ObjectNode schema = NODES.objectNode();
        schema.put("type", "object");
        return new ChatCompletionRequest("stub-model",
                List.of(new ChatMessage("user", "weather in Berlin?")),
                64, null, Boolean.TRUE, null,
                withTools ? List.of(new ToolDefinition("function",
                        new FunctionDefinition("get_weather", "Look up the weather", schema))) : null,
                null, null);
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
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        boolean tools = body.contains("\"tools\"");
        exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream out = exchange.getResponseBody()) {
            String[] deltas = tools
                    ? new String[] {
                        "{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,\"id\":\"call_1\","
                            + "\"type\":\"function\",\"function\":{\"name\":\"get_weather\","
                            + "\"arguments\":\"\"}}]}",
                        "{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"{\\\"city\\\":\"}}]}",
                        "{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"Berlin\\\"}\"}}]}" }
                    : new String[] {
                        "{\"role\":\"assistant\",\"content\":\"the \"}",
                        "{\"content\":\"answer \"}",
                        "{\"content\":\"is 18C\"}" };
            for (String delta : deltas) {
                writeSse(out, chunk(delta, null));
                chunksSent.incrementAndGet();
                sleep(CHUNK_GAP_MS);
            }
            writeSse(out, chunk("{}", tools ? "tool_calls" : "stop"));
            chunksSent.incrementAndGet();
            lastChunkSentAt.set(System.currentTimeMillis());
            writeSse(out, "[DONE]");
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String chunk(String delta, String finishReason) {
        return "{\"id\":\"c1\",\"object\":\"chat.completion.chunk\",\"created\":1,"
                + "\"model\":\"stub-model\",\"choices\":[{\"index\":0,\"delta\":" + delta
                + ",\"finish_reason\":" + (finishReason == null ? "null" : "\"" + finishReason + "\"")
                + "}]}";
    }

    private static void writeSse(OutputStream out, String payload) throws IOException {
        out.write(("data: " + payload + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
