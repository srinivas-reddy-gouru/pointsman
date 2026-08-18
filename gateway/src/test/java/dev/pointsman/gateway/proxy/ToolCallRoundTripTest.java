package dev.pointsman.gateway.proxy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.FunctionDefinition;
import dev.pointsman.gateway.api.dto.ToolCall;
import dev.pointsman.gateway.api.dto.ToolDefinition;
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
 * THE LOOP, CLOSED AND COMPOSED.
 *
 * <p>Tool calling is a two-turn protocol and its halves were built three commits apart: commit 2
 * taught {@link ChatMessage}'s {@code @JsonCreator} to READ {@code tool_calls} and
 * {@code tool_call_id} back off the wire, commit 3 taught the mapper to FORWARD them, and this
 * commit teaches it to EMIT them. Until now nothing asserted the three compose.
 *
 * <p>So the central test does not check a direction. It runs the whole loop: the gateway's own
 * turn-one output is serialized, parsed back as a client would parse it, replayed into turn two,
 * and read off the wire the gateway sends upstream. A break anywhere in those three commits fails
 * it, which is the point — a per-direction test would have passed on all three while the protocol
 * as a whole did not work.
 *
 * <p>Wire truth via the in-JVM loopback stub, the idiom from {@link QuirkWireTest} and
 * {@link ToolExecutionForwardingTest}.
 */
class ToolCallRoundTripTest {

    private static HttpServer stub;
    private static String host;
    private static final Map<String, String> capturedBodies = new ConcurrentHashMap<>();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private final DynamicChatModelCache cache = new DynamicChatModelCache(new SimpleMeterRegistry());
    private final ModelRegistry registry = mock(ModelRegistry.class);

    @BeforeAll
    static void startStub() throws IOException {
        stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.createContext("/", ToolCallRoundTripTest::handle);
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

    // ── turn one: the provider's tool call reaches the client ─────────────────

    @Test
    @DisplayName("turn one: the provider's tool call comes back out of the gateway")
    void turnOneReturnsTheToolCall() {
        ChatCompletionResponse response = providerWith("r-one").complete(toolRequest());

        ChatMessage message = response.choices().get(0).message();
        assertThat(message.toolCalls())
                .as("before this commit the provider's tool call reached the gateway and stopped")
                .isNotNull()
                .singleElement()
                .satisfies(call -> {
                    assertThat(call.id()).isEqualTo("call_1");
                    assertThat(call.type()).isEqualTo("function");
                    assertThat(call.function().name()).isEqualTo("get_weather");
                    assertThat(call.function().arguments()).isEqualTo("{\"city\":\"Berlin\"}");
                    assertThat(call.index())
                            .as("the complete sync shape carries no index - OpenAI omits it there")
                            .isNull();
                });
        assertThat(response.choices().get(0).finishReason())
                .as("the client branches on this to decide whether to run anything; rewriting it "
                        + "would break the loop at its hinge")
                .isEqualTo("tool_calls");
    }

    @Test
    @DisplayName("an ordinary answer carries no tool_calls key at all")
    void anOrdinaryAnswerHasNoToolCallsKey() throws Exception {
        ChatCompletionResponse response = providerWith("r-plain").complete(plainRequest());

        assertThat(response.choices().get(0).message().toolCalls())
                .as("null, not empty - an empty list would put tool_calls: [] on every answer")
                .isNull();
        assertThat(JSON.readTree(JSON.writeValueAsString(response)).at("/choices/0/message").has("tool_calls"))
                .isFalse();
    }

    // ── THE COMPOSITION: turn one's output becomes turn two's input ───────────

    @Test
    @DisplayName("THE LOOP: turn one's emitted message, parsed as a client would, drives turn two")
    void theTwoTurnLoopComposes() throws Exception {
        // Turn one - the gateway emits an assistant message carrying a tool call.
        ChatCompletionResponse turnOne = providerWith("r-loop1").complete(toolRequest());

        // The client's round trip: serialize what the gateway sent, parse it back. This is where
        // commit 2's @JsonCreator earns its keep - a creator missing tool_calls silently drops
        // them HERE, with every single-direction test still green.
        String onTheWire = JSON.writeValueAsString(turnOne.choices().get(0).message());
        ChatMessage asTheClientSeesIt = JSON.readValue(onTheWire, ChatMessage.class);

        assertThat(asTheClientSeesIt.toolCalls())
                .as("the emitted message must survive a client's parse, or turn two cannot exist")
                .isNotNull()
                .hasSize(1);
        String callId = asTheClientSeesIt.toolCalls().get(0).id();

        // Turn two - the client replays that assistant message and adds its tool result.
        ChatCompletionRequest turnTwo = new ChatCompletionRequest(
                "stub-model",
                List.of(new ChatMessage("user", "weather in Berlin?"),
                        asTheClientSeesIt,
                        new ChatMessage("tool", "18C and clear", List.of(), null, null, callId, "get_weather")),
                64, null, Boolean.FALSE, null, List.of(weatherTool()), null, null);

        ChatCompletionResponse turnTwoAnswer = providerWith("r-loop2").complete(turnTwo);

        // THE ARC'S DELIVERABLE, WHOLE: client offered tools, provider asked for one, client ran
        // it and returned the result, provider answered in words. Every commit in this arc exists
        // to make these four steps possible, and until now nothing asserted them end to end.
        assertThat(turnTwoAnswer.choices().get(0).message().content())
                .as("the loop must CLOSE - a tool result has to produce a final answer, not "
                        + "another call")
                .isEqualTo("It is 18C and clear in Berlin.");
        assertThat(turnTwoAnswer.choices().get(0).finishReason()).isEqualTo("stop");
        assertThat(turnTwoAnswer.choices().get(0).message().toolCalls())
                .as("and the final answer carries no tool call of its own")
                .isNull();

        var messages = JSON.readTree(capturedBodies.get("/r-loop2/v1/chat/completions")).get("messages");
        assertThat(messages).hasSize(3);
        assertThat(messages.at("/1/tool_calls/0/id").asText())
                .as("the id the gateway minted on turn one must be the id upstream sees on turn two")
                .isEqualTo("call_1");
        assertThat(messages.at("/1/tool_calls/0/function/arguments").asText())
                .isEqualTo("{\"city\":\"Berlin\"}");
        assertThat(messages.at("/2/role").asText()).isEqualTo("tool");
        assertThat(messages.at("/2/tool_call_id").asText())
                .as("the correlation closes: result answers the call by the same id")
                .isEqualTo("call_1");
    }

    // ── streaming emission ────────────────────────────────────────────────────

    @Test
    @DisplayName("streaming: SPRING AI ALREADY ASSEMBLES tool calls - one chunk, complete arguments")
    void streamingEmitsAnAssembledToolCall() {
        // The stub sends OpenAI's genuine fragmentation: index+id+name, then two partial
        // arguments strings, then a finish chunk. FOUR SSE events.
        List<ChatChunk> chunks = providerWith("r-stream").stream(streamingToolRequest())
                .collectList().block(Duration.ofSeconds(10));

        assertThat(chunks).isNotNull();
        List<ToolCall> emitted = chunks.stream()
                .map(c -> c.choices().get(0).delta().toolCalls())
                .filter(java.util.Objects::nonNull)
                .flatMap(List::stream)
                .toList();

        // ...and exactly ONE tool call comes out, already joined. OpenAiStreamFunctionCallingHelper
        // buffers tool-call chunks and merges them, concatenating `arguments` (its merge() at
        // line 163), because Spring AI needs a COMPLETE call before it could execute one. The
        // gateway never sees the fragments. This is asserted rather than tolerated because the
        // arc's next commit was scoped as "the stream accumulator" - and there is nothing left to
        // accumulate. Building one would be rebuilding what the library already did.
        // ─── THIS IS A DEPENDENCY PIN, NOT A DESCRIPTION OF CURRENT BEHAVIOUR ───
        // IF THIS ASSERTION REDDENS, DO NOT UPDATE THE NUMBER. Spring AI has stopped merging
        // tool-call chunks, and that makes the mapper's SYNTHESIZED INDEX WRONG: it is derived
        // from position within a chunk, which is only correct while the library collapses
        // fragments for us. With real fragments arriving, a continuation for index 1 lands alone
        // in its chunk and is emitted at position 0, silently misattributing arguments between
        // parallel tool calls. Fix the index synthesis (read the raw wire - ReasoningWireCapture
        // is the precedent) BEFORE shipping anything that depends on this.
        //
        // Same standard as M-DEFAULT-RELIED-ON in commit 3: a library behaviour that is
        // load-bearing must redden a test that explains what its change means, rather than being
        // a silent premise.
        assertThat(emitted)
                .as("DEPENDENCY PIN: Spring AI's OpenAiStreamFunctionCallingHelper merges "
                        + "tool-call chunks. If this is no longer 1, the index synthesis in "
                        + "OpenAiDtoMapper.toolCallsOf is now WRONG for parallel tool calls - "
                        + "fix that, do not update this number")
                .hasSize(1);
        assertThat(emitted.get(0).id()).isEqualTo("call_1");
        assertThat(emitted.get(0).function().name()).isEqualTo("get_weather");
        assertThat(emitted.get(0).function().arguments())
                .as("complete, not a fragment: the two partial strings were joined upstream")
                .isEqualTo("{\"city\":\"Berlin\"}");
        assertThat(emitted.get(0).index())
                .as("position-derived, and correct here precisely BECAUSE the library collapsed "
                        + "the fragments - the synthesized index is only unreliable for "
                        + "interleaved parallel calls, which this path cannot produce")
                .isEqualTo(0);

        assertThat(chunks.get(chunks.size() - 1).choices().get(0).finishReason())
                .isEqualTo("tool_calls");
    }

    // ── fixtures ──────────────────────────────────────────────────────────────

    private static ToolDefinition weatherTool() {
        ObjectNode schema = NODES.objectNode();
        schema.put("type", "object");
        schema.putObject("properties").putObject("city").put("type", "string");
        return new ToolDefinition("function",
                new FunctionDefinition("get_weather", "Look up the weather", schema));
    }

    private static ChatCompletionRequest toolRequest() {
        return new ChatCompletionRequest("stub-model",
                List.of(new ChatMessage("user", "weather in Berlin?")),
                64, null, Boolean.FALSE, null, List.of(weatherTool()), NODES.textNode("auto"), null);
    }

    private static ChatCompletionRequest streamingToolRequest() {
        return new ChatCompletionRequest("stub-model",
                List.of(new ChatMessage("user", "weather in Berlin?")),
                64, null, Boolean.TRUE, null, List.of(weatherTool()), NODES.textNode("auto"), null);
    }

    private static ChatCompletionRequest plainRequest() {
        return new ChatCompletionRequest("stub-model",
                List.of(new ChatMessage("user", "just say hi")), 64, null, Boolean.FALSE);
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
        String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        capturedBodies.put(exchange.getRequestURI().getPath(), requestBody);
        boolean wantsTools = requestBody.contains("\"tools\"");

        if (requestBody.contains("\"stream\":true")) {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                // OpenAI's fragmentation: first delta has index+id+name, continuations carry a
                // partial arguments string only.
                writeSse(out, chunk("{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0,"
                        + "\"id\":\"call_1\",\"type\":\"function\",\"function\":"
                        + "{\"name\":\"get_weather\",\"arguments\":\"\"}}]}", null));
                writeSse(out, chunk("{\"tool_calls\":[{\"index\":0,\"function\":"
                        + "{\"arguments\":\"{\\\"city\\\":\"}}]}", null));
                writeSse(out, chunk("{\"tool_calls\":[{\"index\":0,\"function\":"
                        + "{\"arguments\":\"\\\"Berlin\\\"}\"}}]}", null));
                writeSse(out, chunk("{}", "tool_calls"));
                writeSse(out, "[DONE]");
            }
            return;
        }

        // Turn TWO carries a tool result, so the model answers in words rather than calling
        // again - that second hop is what makes this a loop rather than one exchange.
        boolean carriesToolResult = requestBody.contains("tool_call_id");
        String message = carriesToolResult
                ? "{\"role\":\"assistant\",\"content\":\"It is 18C and clear in Berlin.\"}"
                : wantsTools
                ? "{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"call_1\","
                  + "\"type\":\"function\",\"function\":{\"name\":\"get_weather\","
                  + "\"arguments\":\"{\\\"city\\\":\\\"Berlin\\\"}\"}}]}"
                : "{\"role\":\"assistant\",\"content\":\"hi\"}";
        String finish = (wantsTools && !carriesToolResult) ? "tool_calls" : "stop";
        byte[] body = ("{\"id\":\"chatcmpl-stub\",\"object\":\"chat.completion\",\"created\":1,"
                + "\"model\":\"stub-model\",\"choices\":[{\"index\":0,\"message\":" + message
                + ",\"finish_reason\":\"" + finish + "\"}],"
                + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}}")
                .getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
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
