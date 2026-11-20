package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.api.dto.ChatMessage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class TaskTypeClassifierTest {

    private static List<ChatMessage> user(String text) {
        return List.of(new ChatMessage("user", text));
    }

    // ── Code ─────────────────────────────────────────────────────────────────

    @Test
    void detectsWriteCodeRequest() {
        assertThat(TaskTypeClassifier.classify(user("Write a function to reverse a string in Python")))
                .isEqualTo("code");
    }

    @Test
    void detectsDebugRequest() {
        assertThat(TaskTypeClassifier.classify(user("Debug this SQL query, it's returning wrong results")))
                .isEqualTo("code");
    }

    @Test
    void detectsRefactorRequest() {
        assertThat(TaskTypeClassifier.classify(user("Refactor this class to use the builder pattern")))
                .isEqualTo("code");
    }

    // ── Summarize ─────────────────────────────────────────────────────────────

    @Test
    void detectsSummarizeRequest() {
        assertThat(TaskTypeClassifier.classify(user("Summarize this article in three bullet points")))
                .isEqualTo("summarize");
    }

    @Test
    void detectsTldrRequest() {
        assertThat(TaskTypeClassifier.classify(user("Give me a TLDR of this paper")))
                .isEqualTo("summarize");
    }

    @Test
    void detectsOverviewRequest() {
        assertThat(TaskTypeClassifier.classify(user("Provide an overview of quantum computing")))
                .isEqualTo("summarize");
    }

    // ── Extract ───────────────────────────────────────────────────────────────

    @Test
    void detectsExtractRequest() {
        assertThat(TaskTypeClassifier.classify(user("Extract all email addresses from this text")))
                .isEqualTo("extract");
    }

    @Test
    void detectsListAllRequest() {
        assertThat(TaskTypeClassifier.classify(user("List all the companies mentioned in this document")))
                .isEqualTo("extract");
    }

    // ── Chat (default) ────────────────────────────────────────────────────────

    @Test
    void defaultsToChatForAmbiguousRequest() {
        assertThat(TaskTypeClassifier.classify(user("What is the capital of France?")))
                .isEqualTo("chat");
    }

    @Test
    void defaultsToChatForEmptyMessages() {
        assertThat(TaskTypeClassifier.classify(List.of())).isEqualTo("chat");
    }

    @Test
    void defaultsToChatForNullMessages() {
        assertThat(TaskTypeClassifier.classify(null)).isEqualTo("chat");
    }

    // ── Multi-turn: last user message wins ────────────────────────────────────

    @Test
    void usesLastUserMessageNotFirst() {
        List<ChatMessage> conversation = List.of(
                new ChatMessage("user", "Give me a summary of AI"),      // would be "summarize"
                new ChatMessage("assistant", "Here is a summary..."),
                new ChatMessage("user", "Now write me a Python script")  // should win: "code"
        );
        assertThat(TaskTypeClassifier.classify(conversation)).isEqualTo("code");
    }

    @Test
    void ignoresAssistantMessages() {
        List<ChatMessage> msgs = List.of(
                new ChatMessage("system", "You are a coding assistant"),
                new ChatMessage("assistant", "Summarize the data"),  // assistant message — should be ignored
                new ChatMessage("user", "Tell me a joke")
        );
        assertThat(TaskTypeClassifier.classify(msgs)).isEqualTo("chat");
    }

    // -- the X-Task-Type hint door: closed vocabulary, loud typos ---------------

    @Test
    void hintParsesLegalValuesCaseInsensitivelyAndNormalized() {
        assertThat(TaskTypeClassifier.parseHint("reasoning")).isEqualTo("reasoning");
        assertThat(TaskTypeClassifier.parseHint("  Code ")).isEqualTo("code");
        assertThat(TaskTypeClassifier.parseHint("CHAT")).isEqualTo("chat");
    }

    @Test
    void absentHintMeansTheClassifierDecides() {
        assertThat(TaskTypeClassifier.parseHint(null)).isNull();
        assertThat(TaskTypeClassifier.parseHint("   ")).isNull();
    }

    @Test
    void unknownHintRefusesLoudlyWithTheMenu() {
        // The value becomes the bandit sampling-key suffix and the learner materializes a
        // posterior per key, so the vocabulary is CLOSED: a typo pooled silently into ":chat"
        // would poison a posterior, and an open vocabulary would hand callers control of the
        // learner's key cardinality. 400 with the menu, the X-Route-Mode contract.
        assertThatThrownBy(() -> TaskTypeClassifier.parseHint("math"))
                .isInstanceOf(dev.pointsman.gateway.exception.InvalidRouteDirectiveException.class)
                .hasMessageContaining("X-Task-Type")
                .hasMessageContaining("math")
                .hasMessageContaining("reasoning");
    }

    @Test
    void theHintVocabularyIsTheClassifierFourPlusTwoHintOnlyValues() {
        // Two values the classifier NEVER emits, both because no regex can see the property they
        // name. "reasoning": the measured GSM8K split (parity at a fraction of the cost) is a
        // reasoning split the four content categories cannot name. "knowledge": added when the
        // offline replay showed MMLU and HellaSwag ranking two arms in OPPOSITE orders while
        // sharing the "chat" key, so the blended posterior reported neither.
        assertThat(TaskTypeClassifier.HINT_VOCABULARY)
                .containsExactlyInAnyOrder("code", "summarize", "extract", "chat",
                        "reasoning", "knowledge");
        assertThat(TaskTypeClassifier.classify(List.of(
                new ChatMessage("user", "Prove that the square root of 2 is irrational"))))
                .isNotEqualTo("reasoning");
        assertThat(TaskTypeClassifier.classify(List.of(
                new ChatMessage("user", "Which of the following is the capital of Australia?"))))
                .isNotEqualTo("knowledge");
    }

    /**
     * M-KNOWLEDGE-ACCEPTED. The behaviour change: a caller can now key broad factual recall
     * separately from generic continuation. Before this value existed the header 400'd, which is
     * why the split could not be expressed at all - the reason the MMLU/HellaSwag merge in
     * {@code corpus/run.py} was not a lazy choice but the only one the vocabulary allowed.
     */
    @Test
    void M_KNOWLEDGE_ACCEPTED_broadFactualRecallCanBeKeyedSeparately() {
        assertThat(TaskTypeClassifier.parseHint("knowledge")).isEqualTo("knowledge");
        assertThat(TaskTypeClassifier.parseHint("  Knowledge ")).isEqualTo("knowledge");
        assertThat(TaskTypeClassifier.parseHint("KNOWLEDGE")).isEqualTo("knowledge");
    }

    /**
     * M-MENU-MATCHES-VOCABULARY. The accepted set and the 400's menu are two lists that have to
     * agree, and nothing made them. Adding a value is exactly when they drift: add to the set and
     * forget the menu, and a caller sent a legal value gets a refusal whose menu omits it - an
     * announcement that is false about the door it is standing in front of. Structural, so it
     * catches the NEXT value too rather than only this one.
     */
    @Test
    void M_MENU_MATCHES_VOCABULARY_theRefusalListsEveryValueTheDoorAccepts() {
        String menu = catchThrowableOfType(
                () -> TaskTypeClassifier.parseHint("no-such-task"),
                dev.pointsman.gateway.exception.InvalidRouteDirectiveException.class).getMessage();

        assertThat(TaskTypeClassifier.HINT_VOCABULARY)
                .allSatisfy(value -> assertThat(menu)
                        .as("the 400 menu must name every accepted value")
                        .contains(value));
        // …and the other direction: the menu must not advertise a value the door refuses.
        for (String advertised : menu.substring(menu.indexOf("one of: ") + 8)
                .replace(".", "").trim().split("\\|")) {
            assertThat(TaskTypeClassifier.parseHint(advertised))
                    .as("the menu advertises '%s', so the door must accept it", advertised)
                    .isEqualTo(advertised);
        }
    }
}
