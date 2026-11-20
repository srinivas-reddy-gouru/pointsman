package dev.pointsman.gateway.proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.registry.QuirkSet;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.Generation;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Each quirk transform in isolation — pure functions, no HTTP, no Spring context. The wire-level
 * composition (what actually leaves the gateway) is proven separately in {@link QuirkWireTest}.
 */
class QuirkTransformsTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    // ── temperatureClamp ──────────────────────────────────────────────────────

    @Test
    void clampPullsOutOfRangeTemperaturesToTheNearestBound() {
        var clamp = new QuirkSet.TemperatureClamp(0.0, 1.0);
        assertThat(QuirkTransforms.clampTemperature(1.7, clamp)).isEqualTo(1.0);
        assertThat(QuirkTransforms.clampTemperature(-0.3, clamp)).isEqualTo(0.0);
        assertThat(QuirkTransforms.clampTemperature(0.4, clamp)).isEqualTo(0.4);   // in range: untouched
        assertThat(QuirkTransforms.clampTemperature(null, clamp)).isNull();        // provider default
        assertThat(QuirkTransforms.clampTemperature(1.7, null)).isEqualTo(1.7);    // no clamp quirk
    }

    @Test
    void aSingleValuedClampAppliesToAnAbsentTemperatureToo() {
        // Test A, Finding 1, THE RULING STATED: a clamp with min == max is a statement about
        // the MODEL (it accepts exactly one value), not about the caller's input - so it
        // applies even when the caller sent nothing. Without this, an absent temperature
        // passed the clamp as null and Spring AI's model-builder default (0.7, read from the
        // 1.1.0 bytecode) went to the wire AFTER the clamp - Kimi's [1.0, 1.0] then 400'd
        // every temperature-less request while the probe (which sends an explicit value the
        // clamp could fix) kept passing.
        var exactlyOne = new QuirkSet.TemperatureClamp(1.0, 1.0);
        assertThat(QuirkTransforms.clampTemperature(null, exactlyOne)).isEqualTo(1.0);
        assertThat(QuirkTransforms.clampTemperature(0.2, exactlyOne)).isEqualTo(1.0);
        // a RANGE clamp still passes an absent temperature through: min < max is a statement
        // about the caller's input, and absence stays the provider's business
        assertThat(QuirkTransforms.clampTemperature(null,
                new QuirkSet.TemperatureClamp(0.0, 0.5))).isNull();
    }

    // ── systemRole: prepend_user ──────────────────────────────────────────────

    @Test
    void foldMergesSystemTextIntoTheFirstUserMessage() {
        List<ChatMessage> folded = QuirkTransforms.foldSystemIntoFirstUser(List.of(
                new ChatMessage("system", "You are terse."),
                new ChatMessage("user", "Hi"),
                new ChatMessage("assistant", "Hello"),
                new ChatMessage("user", "Bye")));

        assertThat(folded).extracting(ChatMessage::role)
                .containsExactly("user", "assistant", "user");   // no system role remains
        assertThat(folded.get(0).content()).isEqualTo("You are terse.\n\nHi");
        assertThat(folded.get(2).content()).isEqualTo("Bye");    // later turns untouched
    }

    @Test
    void foldJoinsMultipleSystemMessagesAndHandlesTheNoUserCase() {
        List<ChatMessage> folded = QuirkTransforms.foldSystemIntoFirstUser(List.of(
                new ChatMessage("system", "Rule one."),
                new ChatMessage("system", "Rule two.")));

        assertThat(folded).hasSize(1);
        assertThat(folded.get(0).role()).isEqualTo("user");      // system text becomes the user turn
        assertThat(folded.get(0).content()).isEqualTo("Rule one.\n\nRule two.");
    }

    @Test
    void foldTreatsDeveloperAsAnInstructionAndKeepsTheFirstUserTurnWhole() {
        // G07: developer is the instruction class, so a provider with no system role gets it
        // folded like system, not sent as a bare system message it cannot accept. G08: the first
        // user turn keeps its image and name when its text gains the preamble.
        ChatMessage firstUser = new ChatMessage("user", "What is this?",
                List.of(dev.pointsman.gateway.api.dto.ContentPart.text("What is this?"),
                        dev.pointsman.gateway.api.dto.ContentPart.image("https://x/a.png")),
                null, null, null, "alice");
        List<ChatMessage> folded = QuirkTransforms.foldSystemIntoFirstUser(List.of(
                new ChatMessage("developer", "Answer in French."),
                firstUser,
                new ChatMessage("assistant", "Un chat.")));

        assertThat(folded).extracting(ChatMessage::role).containsExactly("user", "assistant");
        assertThat(folded.get(0).content()).isEqualTo("Answer in French.\n\nWhat is this?");
        assertThat(folded.get(0).hasImage()).as("the image survives the fold").isTrue();
        assertThat(folded.get(0).name()).isEqualTo("alice");
        assertThat(folded.get(0).contentParts().stream().filter(p -> "text".equals(p.type())).toList())
                .as("the text is carried in exactly one text part, the folded one")
                .hasSize(1).first().extracting(dev.pointsman.gateway.api.dto.ContentPart::text)
                .isEqualTo("Answer in French.\n\nWhat is this?");
    }

    @Test
    void foldLeavesSystemFreeConversationsUntouched() {
        List<ChatMessage> messages = List.of(new ChatMessage("user", "Hi"));
        assertThat(QuirkTransforms.foldSystemIntoFirstUser(messages)).isSameAs(messages);
    }

    // ── systemRole: developer (wire rename) ───────────────────────────────────

    @Test
    void renameTouchesOnlyMessageRolesAndNothingElse() throws Exception {
        byte[] body = """
                {"model":"m","messages":[{"role":"system","content":"be brief"},
                {"role":"user","content":"a system of equations"}],"temperature":0.7}"""
                .getBytes(StandardCharsets.UTF_8);

        JsonNode out = JSON.readTree(QuirkTransforms.renameSystemRolesTo(body, "developer", JSON));

        assertThat(out.at("/messages/0/role").asText()).isEqualTo("developer");
        assertThat(out.at("/messages/1/role").asText()).isEqualTo("user");
        // CONTENT mentioning "system" is untouched — the rename is structural, not textual.
        assertThat(out.at("/messages/1/content").asText()).isEqualTo("a system of equations");
        assertThat(out.at("/messages/0/content").asText()).isEqualTo("be brief");
        assertThat(out.get("temperature").asDouble()).isEqualTo(0.7);
    }

    @Test
    void renameWithoutSystemMessagesReturnsTheOriginalBytesUntouched() {
        byte[] body = "{\"model\":\"m\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}"
                .getBytes(StandardCharsets.UTF_8);
        assertThat(QuirkTransforms.renameSystemRolesTo(body, "developer", JSON)).isSameAs(body);
    }

    @Test
    void renameForwardsUnparseableBodiesRatherThanCorruptingThem() {
        byte[] garbage = "not json".getBytes(StandardCharsets.UTF_8);
        assertThat(QuirkTransforms.renameSystemRolesTo(garbage, "developer", JSON)).isSameAs(garbage);
    }

    // ── reasoningField (response read) ────────────────────────────────────────

    @Test
    void reasoningOfReadsTheSpringAiMetadataKeyAndToleratesAbsence() {
        Generation withReasoning = new Generation(assistant("answer",
                Map.of(QuirkTransforms.REASONING_METADATA_KEY, "chain of thought")));
        Generation without = new Generation(assistant("answer", Map.of()));
        Generation empty = new Generation(assistant("answer",
                Map.of(QuirkTransforms.REASONING_METADATA_KEY, "")));

        assertThat(QuirkTransforms.reasoningOf(withReasoning)).isEqualTo("chain of thought");
        assertThat(QuirkTransforms.reasoningOf(without)).isNull();
        assertThat(QuirkTransforms.reasoningOf(empty)).isNull();
        assertThat(QuirkTransforms.reasoningOf(null)).isNull();
    }

    private static AssistantMessage assistant(String text, Map<String, Object> metadata) {
        return AssistantMessage.builder().content(text).properties(metadata).build();
    }
}
