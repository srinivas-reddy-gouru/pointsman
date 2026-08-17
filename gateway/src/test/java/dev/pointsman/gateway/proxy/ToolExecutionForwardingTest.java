package dev.pointsman.gateway.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.FunctionCall;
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
import org.springframework.ai.openai.OpenAiChatOptions;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * THE SECURITY RULING, PINNED: <b>the gateway forwards tool definitions and never executes
 * them.</b>
 *
 * <p>A gateway that runs its callers' tool definitions is a security incident, not a feature. It
 * would be acting on arbitrary caller-supplied function specifications from inside the gateway
 * process, which holds the gateway's network position and every provider credential it has. The
 * caller's tools belong to the caller.
 *
 * <h2>Why this needs a test rather than a line of code</h2>
 * <p>Spring AI's default is the dangerous one.
 * {@code ToolCallingChatOptions.DEFAULT_TOOL_EXECUTION_ENABLED} is {@code true} in 1.1.0, and
 * {@code DefaultToolExecutionEligibilityPredicate} tests
 * {@code isInternalToolExecutionEnabled(options) && chatResponse.hasToolCalls()}. So leaving the
 * flag UNSET means execution is ENABLED, and the first provider response carrying
 * {@code tool_calls} sends the gateway into {@code executeToolCalls}. The mapper therefore sets
 * it explicitly, and this class exists so a default that flips in a minor version upgrade reddens
 * a test instead of quietly turning the gateway into a tool executor.
 *
 * <p>Wire truth is proven against an in-JVM loopback stub, the same idiom as {@link QuirkWireTest}
 * — no real provider, and the outbound body is read rather than inferred.
 */
class ToolExecutionForwardingTest {

    private static HttpServer stub;
    private static String host;
    private static final Map<String, String> capturedBodies = new ConcurrentHashMap<>();
    private static final AtomicInteger providerCalls = new AtomicInteger();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private final DynamicChatModelCache cache = new DynamicChatModelCache(new SimpleMeterRegistry());
    private final ModelRegistry registry = mock(ModelRegistry.class);

    @BeforeAll
    static void startStub() throws IOException {
        stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.createContext("/", ToolExecutionForwardingTest::handle);
        stub.start();
        host = "http://127.0.0.1:" + stub.getAddress().getPort();
    }

    @AfterAll
    static void stopStub() {
        stub.stop(0);
    }

    @BeforeEach
    void resetCounters() {
        providerCalls.set(0);
        capturedBodies.clear();
    }

    @AfterEach
    void cleanUp() {
        cache.shutdown();
    }

    // ── The ruling ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("THE RULING: internal tool execution is explicitly disabled, never left to the default")
    void internalToolExecutionIsExplicitlyDisabled() {
        OpenAiChatOptions options = (OpenAiChatOptions)
                OpenAiDtoMapper.buildPrompt(toolRequest(NODES.textNode("auto"))).getOptions();

        assertThat(options.getInternalToolExecutionEnabled())
                .as("must be an explicit FALSE, not null. Null means Spring AI's default, and that "
                        + "default is TRUE - the gateway would execute caller-supplied tools")
                .isNotNull()
                .isFalse();
    }

    @Test
    @DisplayName("THE RULING, behaviourally: a provider answering with tool_calls does not trigger execution")
    void aProviderToolCallDoesNotMakeTheGatewayExecuteAnything() throws Exception {
        OpenAiCompatibleProvider provider = providerWith("t-exec");

        provider.complete(toolRequest(NODES.textNode("auto")));

        // If internal execution were enabled, the eligibility predicate would fire on this
        // response and the gateway would try to run "get_weather" itself - which, with no
        // ToolCallback registered, throws rather than returning the calls to the caller. Exactly
        // one provider call and a clean return is what forwarding looks like from the outside.
        assertThat(providerCalls.get())
                .as("a second provider call means the gateway executed a tool and fed the result "
                        + "back to the model - the tool-agent loop this gateway must never enter")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("no tool callbacks are registered - registering one is what would make a tool runnable")
    void noToolCallbacksAreRegistered() {
        OpenAiChatOptions options = (OpenAiChatOptions)
                OpenAiDtoMapper.buildPrompt(toolRequest(NODES.textNode("auto"))).getOptions();

        assertThat(options.getToolCallbacks())
                .as("a callback is the executable half; the gateway registers none")
                .isEmpty();
        assertThat(options.getToolNames())
                .as("named tools resolve to callbacks too, and would also rewrite the tools array")
                .isEmpty();
    }

    // ── The forwarding itself ─────────────────────────────────────────────────

    @Test
    @DisplayName("a request carrying tools reaches the provider with tools attached")
    void toolsReachTheProviderOnTheWire() throws Exception {
        providerWith("t-fwd").complete(toolRequest(NODES.textNode("auto")));

        JsonNode body = JSON.readTree(capturedBodies.get("/t-fwd/v1/chat/completions"));
        assertThat(body.has("tools")).as("the tools array must reach the provider").isTrue();
        assertThat(body.at("/tools/0/type").asText()).isEqualTo("function");
        assertThat(body.at("/tools/0/function/name").asText()).isEqualTo("get_weather");
        assertThat(body.at("/tools/0/function/description").asText())
                .as("description and name are easy to transpose - the Spring AI constructor takes "
                        + "description FIRST")
                .isEqualTo("Look up the weather");
        assertThat(body.at("/tools/0/function/parameters/properties/city/type").asText())
                .as("the caller's JSON Schema crosses structurally intact, not flattened")
                .isEqualTo("string");
    }

    @Test
    @DisplayName("tool_choice survives as a string AND as an object - commit 2's raw JsonNode, tested")
    void toolChoiceSurvivesBothForms() throws Exception {
        providerWith("t-str").complete(toolRequest(NODES.textNode("required")));
        assertThat(JSON.readTree(capturedBodies.get("/t-str/v1/chat/completions")).get("tool_choice").asText())
                .isEqualTo("required");

        ObjectNode named = NODES.objectNode();
        named.put("type", "function");
        named.putObject("function").put("name", "get_weather");
        providerWith("t-obj").complete(toolRequest(named));

        JsonNode choice = JSON.readTree(capturedBodies.get("/t-obj/v1/chat/completions")).get("tool_choice");
        assertThat(choice.isObject())
                .as("the object form must stay an object - modelling this as a sealed type was "
                        + "declined in commit 2 precisely so this needs no code to survive")
                .isTrue();
        assertThat(choice.at("/function/name").asText()).isEqualTo("get_weather");
    }

    @Test
    @DisplayName("parallel_tool_calls reaches the wire under its snake_case name")
    void parallelToolCallsReachesTheWire() throws Exception {
        providerWith("t-par").complete(toolRequest(NODES.textNode("auto")));

        JsonNode body = JSON.readTree(capturedBodies.get("/t-par/v1/chat/completions"));
        assertThat(body.has("parallel_tool_calls")).isTrue();
        assertThat(body.get("parallel_tool_calls").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("a tool-role result and its assistant tool_calls both cross to the provider")
    void theSecondTurnOfAToolConversationCrosses() throws Exception {
        ChatCompletionRequest secondTurn = new ChatCompletionRequest(
                "stub-model",
                List.of(new ChatMessage("user", "weather in Berlin?"),
                        new ChatMessage("assistant", null, List.of(), null,
                                List.of(new ToolCall("call_1", "function",
                                        new FunctionCall("get_weather", "{\"city\":\"Berlin\"}"))),
                                null, null),
                        new ChatMessage("tool", "18C and clear", List.of(), null,
                                null, "call_1", "get_weather")),
                64, null, Boolean.FALSE, null, List.of(weatherTool()), null, null);

        providerWith("t-turn").complete(secondTurn);

        JsonNode messages = JSON.readTree(capturedBodies.get("/t-turn/v1/chat/completions")).get("messages");
        assertThat(messages).hasSize(3);
        assertThat(messages.at("/1/tool_calls/0/id"))
                .as("the assistant's tool_calls must survive the hop, or the model receives a "
                        + "tool result for a call it has no record of making")
                .isNotNull();
        assertThat(messages.at("/1/tool_calls/0/id").asText()).isEqualTo("call_1");
        assertThat(messages.at("/2/role").asText()).isEqualTo("tool");
        assertThat(messages.at("/2/tool_call_id").asText())
                .as("tool_call_id is the client's correlation and is carried verbatim")
                .isEqualTo("call_1");
    }

    @Test
    @DisplayName("a tool type this build cannot represent is refused by name, not silently rewritten")
    void anUnrepresentableToolTypeIsRefusedByName() {
        ChatCompletionRequest exotic = new ChatCompletionRequest(
                "stub-model", List.of(new ChatMessage("user", "hi")), 64, null, Boolean.FALSE, null,
                List.of(new ToolDefinition("retrieval",
                        new FunctionDefinition("x", "y", NODES.objectNode()))),
                null, null);

        assertThatThrownBy(() -> OpenAiDtoMapper.buildPrompt(exotic))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("retrieval")
                .as("Spring AI's Type enum has only FUNCTION, so an unknown type cannot be "
                        + "forwarded; rewriting it to 'function' would make the pipe lie");
    }

    // ── fixtures ──────────────────────────────────────────────────────────────

    private static ToolDefinition weatherTool() {
        ObjectNode schema = NODES.objectNode();
        schema.put("type", "object");
        schema.putObject("properties").putObject("city").put("type", "string");
        return new ToolDefinition("function",
                new FunctionDefinition("get_weather", "Look up the weather", schema));
    }

    private static ChatCompletionRequest toolRequest(JsonNode toolChoice) {
        return new ChatCompletionRequest(
                "stub-model", List.of(new ChatMessage("user", "weather in Berlin?")),
                64, null, Boolean.FALSE, null,
                List.of(weatherTool()), toolChoice, Boolean.TRUE);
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

    /** Always answers with a tool call, which is what makes the execution predicate eligible. */
    private static void handle(HttpExchange exchange) throws IOException {
        providerCalls.incrementAndGet();
        capturedBodies.put(exchange.getRequestURI().getPath(),
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));

        byte[] body = ("{\"id\":\"chatcmpl-stub\",\"object\":\"chat.completion\",\"created\":1,"
                + "\"model\":\"stub-model\",\"choices\":[{\"index\":0,\"message\":"
                + "{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"call_1\","
                + "\"type\":\"function\",\"function\":{\"name\":\"get_weather\","
                + "\"arguments\":\"{\\\"city\\\":\\\"Berlin\\\"}\"}}]},"
                + "\"finish_reason\":\"tool_calls\"}],"
                + "\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":2,\"total_tokens\":5}}")
                .getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }
}
