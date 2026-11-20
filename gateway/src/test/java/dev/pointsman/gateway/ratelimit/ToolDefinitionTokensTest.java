package dev.pointsman.gateway.ratelimit;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.FunctionDefinition;
import dev.pointsman.gateway.api.dto.ToolDefinition;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T-3: tool definitions are prompt tokens, and they were counted as zero.
 *
 * <p>{@code RequestProfile} counts message content; a tool definition is not message content. The
 * provider bills it as input regardless, and a realistic multi-function array rides along on EVERY
 * turn of an agent loop — so TPM admission and the budget pre-check under-reserved by exactly that
 * much, on the traffic shape most likely to run hot.
 *
 * <p>Same proxy failure as the streamed-tool-call billing bug: an input derived from a field that
 * stopped covering what it used to. This is its request-side sibling, and the estimate does not
 * need to be accurate — it needs to not be zero, because the exit reconcile corrects it.
 */
class ToolDefinitionTokensTest {

    private final TokenEstimator estimator = new TokenEstimator(512);

    private static ToolDefinition tool(String name, int schemaFields) {
        ObjectNode schema = JsonNodeFactory.instance.objectNode();
        schema.put("type", "object");
        ObjectNode props = schema.putObject("properties");
        for (int i = 0; i < schemaFields; i++) {
            props.putObject("field_number_" + i).put("type", "string")
                 .put("description", "a reasonably wordy description of field " + i);
        }
        return new ToolDefinition("function",
                new FunctionDefinition(name, "does the " + name + " thing", schema));
    }

    private static ChatCompletionRequest request(List<ToolDefinition> tools) {
        return new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", "book me a flight")),
                256, null, false, null, tools, null, null);
    }

    @Test
    @DisplayName("a five-function tool array is not free")
    void toolDefinitionsAreCounted() {
        List<ToolDefinition> five = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            five.add(tool("function_" + i, 4));
        }
        long withoutTools = estimator.promptEstimate(request(null));
        long withTools = estimator.promptEstimate(request(five));

        assertThat(withTools)
                .as("counted as zero, TPM admission and the budget pre-check under-reserve by the "
                        + "whole tool array on every agent turn")
                .isGreaterThan(withoutTools);
        assertThat(withTools - withoutTools)
                .as("a realistic five-function array is hundreds of tokens, not a rounding error")
                .isGreaterThan(100L);
    }

    @Test
    @DisplayName("more tools cost more - the estimate scales rather than being a flat surcharge")
    void theEstimateScalesWithTheToolArray() {
        long one = estimator.promptEstimate(request(List.of(tool("a", 4))));
        long three = estimator.promptEstimate(request(List.of(tool("a", 4), tool("b", 4), tool("c", 4))));

        assertThat(three).isGreaterThan(one);
    }

    @Test
    @DisplayName("offering no tools changes nothing - existing traffic reserves exactly as before")
    void noToolsMeansNoChange() {
        ChatCompletionRequest plain = new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", "book me a flight")), 256, null, false);

        assertThat(estimator.promptEstimate(request(null)))
                .as("the tool term must be exactly zero when nothing was offered")
                .isEqualTo(estimator.promptEstimate(plain));
    }

    @Test
    @DisplayName("an empty tools array is also free - it offers nothing")
    void anEmptyToolArrayCostsNothing() {
        assertThat(estimator.promptEstimate(request(List.of())))
                .isEqualTo(estimator.promptEstimate(request(null)));
    }
}
