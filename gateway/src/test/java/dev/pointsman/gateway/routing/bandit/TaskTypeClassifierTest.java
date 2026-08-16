package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.api.dto.ChatMessage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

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
}
