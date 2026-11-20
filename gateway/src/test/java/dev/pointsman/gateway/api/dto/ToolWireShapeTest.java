package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The wire shape of tool pass-through: what the client sends must be what comes back out of
 * Jackson, in BOTH directions.
 *
 * <p>Serialization and deserialization are separate properties here and only one of them is
 * obvious. A record component annotated {@code @JsonProperty} is written to JSON by its accessor
 * with no further ceremony — but {@link ChatMessage} reads through an explicit
 * {@code @JsonCreator}, and for a record that creator is the entire read path. A component absent
 * from its parameter list is discarded on read while looking completely correct in the source.
 * These pins assert the round trip rather than either half.
 */
class ToolWireShapeTest {

    /**
     * Configured the way the application's mapper is, which for Spring Boot means
     * {@code FAIL_ON_UNKNOWN_PROPERTIES} is OFF — the leniency {@link ChatCompletionRequest}'s
     * javadoc promises newer clients for TOLERATED metadata and for fields nobody has named
     * yet; since ruling R5 the answer-affecting controls are declared and either forwarded or
     * refused by name, no longer dropped.
     *
     * <p>It matters here for a reason worth writing down: {@code isStreaming()} is a derived
     * convenience accessor, but it is ALSO getter-shaped, so Jackson serializes a phantom
     * {@code "streaming"} key that is not a record component and that nothing reads back. A strict
     * mapper rejects it on the return leg. Production never meets this — nothing in main
     * serializes a request; providers are fed through Spring AI's own objects — so the pin uses
     * the real semantics rather than inventing a stricter world to test against.
     */
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    private static <T> T roundTrip(T value, Class<T> type) throws Exception {
        return MAPPER.readValue(MAPPER.writeValueAsString(value), type);
    }

    private static ToolDefinition weatherTool() {
        ObjectNode schema = NODES.objectNode();
        schema.put("type", "object");
        schema.putObject("properties").putObject("city").put("type", "string");
        return new ToolDefinition("function",
                new FunctionDefinition("get_weather", "Look up the weather", schema));
    }

    @Test
    @DisplayName("a request carrying tools, tool_choice and parallel_tool_calls round-trips unchanged")
    void requestWithToolsRoundTrips() throws Exception {
        ChatCompletionRequest original = new ChatCompletionRequest(
                "gpt-4o", List.of(new ChatMessage("user", "weather in Berlin?")),
                256, 0.2d, Boolean.FALSE, null,
                List.of(weatherTool()), NODES.textNode("auto"), Boolean.TRUE);

        assertThat(roundTrip(original, ChatCompletionRequest.class)).isEqualTo(original);
    }

    @Test
    @DisplayName("the wire keys are OpenAI's, not the record's - a client sends snake_case")
    void wireKeysAreSnakeCase() throws Exception {
        ChatCompletionRequest original = new ChatCompletionRequest(
                "gpt-4o", List.of(new ChatMessage("user", "hi")), null, null, null, null,
                List.of(weatherTool()), NODES.textNode("required"), Boolean.FALSE);

        JsonNode json = MAPPER.readTree(MAPPER.writeValueAsString(original));
        assertThat(json.has("tool_choice")).isTrue();
        assertThat(json.has("parallel_tool_calls")).isTrue();
        assertThat(json.has("toolChoice")).as("the camelCase name must not reach the wire").isFalse();
        assertThat(json.has("parallelToolCalls")).isFalse();
    }

    @Test
    @DisplayName("tool_choice survives as BOTH a string and an object - the union is not modelled")
    void toolChoiceSurvivesEitherForm() throws Exception {
        ObjectNode named = NODES.objectNode();
        named.put("type", "function");
        named.putObject("function").put("name", "get_weather");

        for (JsonNode choice : List.of(NODES.textNode("none"), named)) {
            ChatCompletionRequest original = new ChatCompletionRequest(
                    "gpt-4o", List.of(new ChatMessage("user", "hi")), null, null, null, null,
                    List.of(weatherTool()), choice, null);
            assertThat(roundTrip(original, ChatCompletionRequest.class).toolChoice())
                    .as("tool_choice form %s did not survive", choice.getNodeType())
                    .isEqualTo(choice);
        }
    }

    @Test
    @DisplayName("an assistant message's tool_calls survive DESERIALIZATION - the second turn depends on it")
    void assistantToolCallsSurviveTheReadPath() throws Exception {
        ChatMessage assistant = new ChatMessage("assistant", null, List.of(), null,
                List.of(new ToolCall("call_abc123", "function",
                        new FunctionCall("get_weather", "{\"city\":\"Berlin\"}"))),
                null, null);

        ChatMessage back = roundTrip(assistant, ChatMessage.class);
        assertThat(back).isEqualTo(assistant);
        assertThat(back.toolCalls()).singleElement()
                .satisfies(call -> {
                    assertThat(call.id()).isEqualTo("call_abc123");
                    assertThat(call.function().arguments())
                            .as("arguments cross as an opaque string - the gateway does not parse "
                                    + "what a model may well have emitted malformed")
                            .isEqualTo("{\"city\":\"Berlin\"}");
                });
    }

    @Test
    @DisplayName("a tool-role result message keeps tool_call_id and name - the correlation the client owns")
    void toolResultMessageRoundTrips() throws Exception {
        ChatMessage result = new ChatMessage("tool", "18C and clear", List.of(), null,
                null, "call_abc123", "get_weather");

        ChatMessage back = roundTrip(result, ChatMessage.class);
        assertThat(back).isEqualTo(result);
        assertThat(back.toolCallId()).isEqualTo("call_abc123");
        assertThat(back.name()).isEqualTo("get_weather");
    }

    @Test
    @DisplayName("reasoning_content survives the read path too - it did not before this creator change")
    void reasoningContentSurvivesTheReadPath() throws Exception {
        ChatMessage reasoned = new ChatMessage("assistant", "42", List.of(), "let me think");

        assertThat(roundTrip(reasoned, ChatMessage.class).reasoningContent())
                .as("the creator previously took only role and content, so reasoning_content was "
                        + "written to JSON and silently discarded on read. That is not academic: "
                        + "RedisResponseStore deserializes a cached ChatCompletionResponse, so the "
                        + "same prompt returned reasoning on a cache MISS and none on a HIT")
                .isEqualTo("let me think");
    }

    @Test
    @DisplayName("absent tools stays absent - an empty array is a different request")
    void absentToolsAreNotNormalisedToEmpty() throws Exception {
        ChatCompletionRequest noTools = new ChatCompletionRequest(
                "gpt-4o", List.of(new ChatMessage("user", "hi")), null, null, null, null);
        assertThat(noTools.tools()).isNull();
        assertThat(roundTrip(noTools, ChatCompletionRequest.class).tools()).isNull();

        ChatCompletionRequest emptyTools = new ChatCompletionRequest(
                "gpt-4o", List.of(new ChatMessage("user", "hi")), null, null, null, null,
                List.of(), NODES.textNode("auto"), null);
        assertThat(roundTrip(emptyTools, ChatCompletionRequest.class).tools())
                .as("an explicitly empty tools array must not collapse into absent")
                .isEmpty();
    }

    @Test
    @DisplayName("a plain user message emits no tool keys at all")
    void plainMessageCarriesNoToolKeys() throws Exception {
        JsonNode json = MAPPER.readTree(MAPPER.writeValueAsString(new ChatMessage("user", "hi")));
        assertThat(json.has("tool_calls"))
                .as("normalising toolCalls to an empty list would put tool_calls: [] on every "
                        + "message the gateway builds and change what upstream receives")
                .isFalse();
        assertThat(json.has("tool_call_id")).isFalse();
        assertThat(json.has("name")).isFalse();
    }
}
