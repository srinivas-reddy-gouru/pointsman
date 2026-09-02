package dev.pointsman.gateway.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pointsman.gateway.api.dto.ChatChoiceDelta;
import dev.pointsman.gateway.api.dto.ChatChunk;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.FunctionDefinition;
import dev.pointsman.gateway.api.dto.ToolDefinition;
import dev.pointsman.gateway.ratelimit.TokenEstimator;
import dev.pointsman.gateway.routing.RequestProfile.Heuristics;
import dev.pointsman.gateway.routing.bandit.TaskTypeClassifier;
import dev.pointsman.gateway.streaming.StreamAccumulator;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * The lifted request heuristics: the chars-per-token divisor and the two smart-routing lines.
 *
 * <p>Two rulings ride on these pins. The divisor is ONE setting with four readers (the profile,
 * the estimator's tool-definition twin, the LinTS prompt-length feature, the streamed-completion
 * charge) - the "wrong in the same direction" ruling in {@code TokenEstimator} requires the tool
 * count and the message count to move together, so the pin is that they agree at ANY divisor.
 * And the shipped defaults are pinned by value: lifting a buried number must not change it.
 */
class RequestHeuristicsTest {

    @AfterEach
    void restoreShippedHeuristics() {
        RequestProfile.configure(Heuristics.DEFAULTS);
    }

    private static ChatCompletionRequest req(String... contents) {
        List<ChatMessage> messages = java.util.Arrays.stream(contents)
                .map(c -> new ChatMessage("user", c)).toList();
        return new ChatCompletionRequest("ignored", messages, null, null, false);
    }

    private static ChatCompletionRequest withTool(String description) {
        ObjectNode schema = JsonNodeFactory.instance.objectNode();
        ToolDefinition tool = new ToolDefinition("function",
                new FunctionDefinition("f", description, schema));
        return new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", "x".repeat(400))),
                256, null, false, null, List.of(tool), null, null);
    }

    @Test
    @DisplayName("the shipped values are exactly what the buried constants were")
    void theDefaultsAreTheOldConstants() {
        assertThat(Heuristics.DEFAULTS)
                .isEqualTo(new Heuristics(4, 2000, 6, 500, 3));
        assertThat(RequestProfile.heuristics()).isEqualTo(Heuristics.DEFAULTS);
    }

    @Test
    @DisplayName("the divisor moves the profile, the tool twin, the LinTS feature and the stream charge together")
    void oneDivisorFourReaders() {
        String text = "x".repeat(400);
        TokenEstimator estimator = new TokenEstimator(4096);
        for (int divisor : new int[] {1, 2, 4, 8}) {
            RequestProfile.configure(Heuristics.DEFAULTS.withCharsPerToken(divisor));
            int expected = 400 / divisor;
            assertThat(RequestProfile.of(req(text)).estimatedTokens()).as("profile at /%d", divisor)
                    .isEqualTo(expected);
            assertThat(TaskTypeClassifier.estimateTokens(List.of(new ChatMessage("user", text))))
                    .as("LinTS feature at /%d", divisor).isEqualTo(expected);
            StreamAccumulator acc = new StreamAccumulator();
            acc.add(new ChatChunk("id1", "chat.completion.chunk", 1_700_000_000L, "gpt-4o-mini",
                    List.of(new ChatChoiceDelta(0, new ChatMessage("assistant", text), null))));
            assertThat(acc.estimatedCompletionTokens()).as("stream charge at /%d", divisor)
                    .isEqualTo(expected);
            // The twin: a tool description of the same length counts the same as a message of it.
            long promptWithTool = estimator.promptEstimate(withTool(text));
            long promptAlone = estimator.promptEstimate(withTool(""));
            long toolShare = promptWithTool - promptAlone;
            assertThat(toolShare).as("tool twin at /%d", divisor).isEqualTo(expected);
        }
    }

    @Test
    @DisplayName("the quality and balanced lines gate the inferred mode, tokens OR messages")
    void theLinesGateTheMode() {
        // Shipped: 60 chars is 15 tokens, one message, no system prompt: COST.
        assertThat(RequestProfile.of(req("x".repeat(60))).suggestedMode()).isEqualTo(RoutingMode.COST);
        // Lower the quality token line under it: QUALITY.
        RequestProfile.configure(new Heuristics(4, 10, 6, 5, 3));
        assertThat(RequestProfile.of(req("x".repeat(60))).suggestedMode()).isEqualTo(RoutingMode.QUALITY);
        // Lower only the balanced message line to 2: two short messages are BALANCED, one is COST.
        RequestProfile.configure(new Heuristics(4, 2000, 6, 500, 2));
        assertThat(RequestProfile.of(req("hi", "there")).suggestedMode()).isEqualTo(RoutingMode.BALANCED);
        assertThat(RequestProfile.of(req("hi")).suggestedMode()).isEqualTo(RoutingMode.COST);
        // The quality message line at 2 outranks the balanced one.
        RequestProfile.configure(new Heuristics(4, 2000, 2, 500, 2));
        assertThat(RequestProfile.of(req("hi", "there")).suggestedMode()).isEqualTo(RoutingMode.QUALITY);
    }

    @Test
    @DisplayName("a divisor under one or a threshold under one is refused, never silently floored")
    void nonsenseIsRefused() {
        assertThatThrownBy(() -> new Heuristics(0, 2000, 6, 500, 3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Heuristics(4, 0, 6, 500, 3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Heuristics(4, 2000, 6, 500, 0)).isInstanceOf(IllegalArgumentException.class);
        // A balanced line above the quality line would make BALANCED unreachable: refused too.
        assertThatThrownBy(() -> new Heuristics(4, 500, 6, 2000, 3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Heuristics(4, 2000, 3, 500, 6)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("the five properties bind from the environment and reach the static factory")
    void thePropertiesArrive() {
        new ApplicationContextRunner()
                .withUserConfiguration(RequestHeuristics.class)
                .withPropertyValues(
                        "pointsman.estimate.chars-per-token=3",
                        "pointsman.routing.smart.quality-token-threshold=1500",
                        "pointsman.routing.smart.quality-message-threshold=8",
                        "pointsman.routing.smart.balanced-token-threshold=400",
                        "pointsman.routing.smart.balanced-message-threshold=4")
                .run(ctx -> {
                    assertThat(ctx).hasSingleBean(RequestHeuristics.class);
                    assertThat(RequestProfile.heuristics())
                            .isEqualTo(new Heuristics(3, 1500, 8, 400, 4));
                });
        new ApplicationContextRunner()
                .withUserConfiguration(RequestHeuristics.class)
                .run(ctx -> assertThat(RequestProfile.heuristics()).isEqualTo(Heuristics.DEFAULTS));
    }
}
