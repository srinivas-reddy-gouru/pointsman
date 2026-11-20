package dev.pointsman.gateway.api.dto;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.module.blackbird.BlackbirdModule;
import dev.pointsman.gateway.config.JacksonConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Blackbird pin (the ordered check, not a mutation): the module must actually reach Boot's
 * auto-configured mapper, and the OpenAI wire contract must survive the access-path swap
 * byte-for-byte. Blackbird replaces reflection with generated MethodHandle access for the SAME
 * serialization; the two places that could notice are exactly this codebase's two wire quirks -
 * explicit {@code @JsonProperty} names on record components (max_tokens, tool_choice,
 * parallel_tool_calls) and the {@code @JsonCreator} that IS a record's entire read path (a
 * component absent from it is silently discarded while looking correct in source). Both are
 * asserted through a Blackbird-registered mapper.
 */
class JacksonBlackbirdWireShapeTest {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

    @Test
    @DisplayName("Boot's auto-configuration registers the Module bean into ITS mapper")
    void bootAutoConfigurationPicksUpTheModuleBean() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
                .withUserConfiguration(JacksonConfig.class)
                .run(ctx -> {
                    ObjectMapper mapper = ctx.getBean(ObjectMapper.class);
                    assertThat(mapper.getRegisteredModuleIds())
                            .as("the /v1 hot path's mapper carries Blackbird")
                            .anyMatch(id -> String.valueOf(id).contains("blackbird"));
                });
    }

    @Test
    @DisplayName("the OpenAI wire shape round-trips through a Blackbird mapper unchanged")
    void wireShapeRoundTripsThroughBlackbird() throws Exception {
        // The production semantics: FAIL_ON_UNKNOWN_PROPERTIES off (the leniency the request
        // javadoc promises for tolerated metadata; the answer-affecting controls are declared
        // since ruling R5), plus Blackbird - the thing under test.
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new BlackbirdModule())
                .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

        ObjectNode schema = NODES.objectNode();
        schema.put("type", "object");
        ChatCompletionRequest request = new ChatCompletionRequest(
                "gpt-4o-mini",
                List.of(new ChatMessage("user", "what is the weather in Paris")),
                128, 0.2, false, null,
                List.of(new ToolDefinition("function",
                        new FunctionDefinition("get_weather", "current weather", schema))),
                NODES.textNode("auto"), Boolean.TRUE);

        String json = mapper.writeValueAsString(request);
        JsonNode tree = mapper.readTree(json);
        // The explicit @JsonProperty names - the wire contract, not the Java names.
        assertThat(tree.has("max_tokens")).isTrue();
        assertThat(tree.has("tool_choice")).isTrue();
        assertThat(tree.has("parallel_tool_calls")).isTrue();
        assertThat(tree.get("tools").get(0).get("function").get("name").asText())
                .isEqualTo("get_weather");

        ChatCompletionRequest back = mapper.readValue(json, ChatCompletionRequest.class);
        assertThat(back.maxTokens()).isEqualTo(128);
        assertThat(back.temperature()).isEqualTo(0.2);
        assertThat(back.parallelToolCalls()).isTrue();
        assertThat(back.toolChoice().asText()).isEqualTo("auto");
        assertThat(back.tools().get(0).function().name()).isEqualTo("get_weather");
        assertThat(back.messages().get(0).content()).isEqualTo("what is the weather in Paris");

        // The response leg: usage's snake_case trio and the choice's finish_reason, through the
        // record @JsonCreator read paths.
        ChatCompletionResponse response = new ChatCompletionResponse(
                "chatcmpl-bb", "chat.completion", 1_700_000_000L, "gpt-4o-mini",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "Sunny."), "stop")),
                new Usage(11, 7, 18));
        String rjson = mapper.writeValueAsString(response);
        JsonNode rtree = mapper.readTree(rjson);
        assertThat(rtree.get("usage").has("prompt_tokens")).isTrue();
        assertThat(rtree.get("choices").get(0).has("finish_reason")).isTrue();

        ChatCompletionResponse rback = mapper.readValue(rjson, ChatCompletionResponse.class);
        assertThat(rback.usage().promptTokens()).isEqualTo(11);
        assertThat(rback.usage().completionTokens()).isEqualTo(7);
        assertThat(rback.choices().get(0).finishReason()).isEqualTo("stop");
        assertThat(rback.choices().get(0).message().content()).isEqualTo("Sunny.");
    }
}
