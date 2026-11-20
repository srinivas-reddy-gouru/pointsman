package dev.pointsman.gateway.cache.content;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.cache.Modality;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ContentExtractorTest {

    private final ContentExtractor extractor = new ContentExtractor();

    private static ChatCompletionRequest req(ChatMessage... messages) {
        return new ChatCompletionRequest("gpt-4o-mini", List.of(messages), 256, null, false);
    }

    @Test
    void singleMessageYieldsOneTextPartWithRolePrefix() {
        var parts = extractor.extract(req(new ChatMessage("user", "Hello world")));

        assertThat(parts).hasSize(1);
        assertThat(parts.get(0)).isInstanceOf(ContentPart.TextPart.class);
        assertThat(parts.get(0).modality()).isEqualTo(Modality.TEXT);
        assertThat(((ContentPart.TextPart) parts.get(0)).text()).isEqualTo("user: Hello world");
    }

    @Test
    void multipleMessagesPreserveRoleAndOrder() {
        var parts = extractor.extract(req(
                new ChatMessage("system", "Be concise"),
                new ChatMessage("user", "Hi")));

        String text = ((ContentPart.TextPart) parts.get(0)).text();
        assertThat(text).isEqualTo("system: Be concise\nuser: Hi");
    }

    @Test
    void whitespaceIsTrimmedAtTheEndsOnlyAndEverythingInsideIsExact_R3() {
        // Until the September 2026 review this pinned "  Hello   World!  " -> "user: Hello World!":
        // every inner run of whitespace collapsed, so two programs differing only in indentation
        // shared a cache entry. Ruling R3: L1 is exact; trim the ends, change nothing inside.
        var parts = extractor.extract(req(new ChatMessage("user", "  Hello   World!  ")));
        assertThat(((ContentPart.TextPart) parts.get(0)).text()).isEqualTo("user: Hello   World!");
        var indented = extractor.extract(req(new ChatMessage("user", "if x:\n    print('yes')")));
        assertThat(((ContentPart.TextPart) indented.get(0)).text()).isEqualTo("user: if x:\n    print('yes')");
    }

    @Test
    void nullContentBecomesEmpty() {
        var parts = extractor.extract(req(new ChatMessage("user", null)));
        assertThat(((ContentPart.TextPart) parts.get(0)).text()).isEqualTo("user:");
    }

    // ── Question view (L2 embedding) — system turns excluded ─────────────────────────

    @Test
    void extractQueryDropsSystemAndDeveloperTurns() {
        var parts = extractor.extractQuery(req(
                new ChatMessage("system", "Be concise"),
                new ChatMessage("developer", "Answer in JSON"),
                new ChatMessage("user", "Hi")));

        // Only the user turn survives — the system/developer turns shape the answer, not the question.
        assertThat(((ContentPart.TextPart) parts.get(0)).text()).isEqualTo("user: Hi");
    }

    @Test
    void extractQueryWithOnlySystemYieldsEmptyPart() {
        var parts = extractor.extractQuery(req(new ChatMessage("system", "Be concise")));
        assertThat(parts).hasSize(1);
        assertThat(((ContentPart.TextPart) parts.get(0)).text()).isEmpty();
    }

    @Test
    void extractQueryReturnsOnlyTheLatestUserTurnInAMultiTurnChat() {
        // Earlier turns are conversational context, not the question — only the last user turn is embedded.
        var parts = extractor.extractQuery(req(
                new ChatMessage("system", "Be concise"),
                new ChatMessage("user", "Capital of Germany?"),
                new ChatMessage("assistant", "Berlin."),
                new ChatMessage("user", "And of France?")));

        assertThat(((ContentPart.TextPart) parts.get(0)).text()).isEqualTo("user: And of France?");
    }

    // ── Conversation prefix (L2 scope) ───────────────────────────────────────────────

    @Test
    void conversationPrefixIsEmptyForASingleTurnRequest() {
        assertThat(extractor.conversationPrefix(req(new ChatMessage("user", "Hi")))).isEmpty();
        assertThat(extractor.conversationPrefix(req(
                new ChatMessage("system", "Be concise"),
                new ChatMessage("user", "Hi")))).isEmpty();
    }

    @Test
    void conversationPrefixIsTheNonSystemTurnsBeforeTheLatestUserTurn() {
        String prefix = extractor.conversationPrefix(req(
                new ChatMessage("system", "Be concise"),     // scoped separately, excluded here
                new ChatMessage("user", "Capital of Germany?"),
                new ChatMessage("assistant", "Berlin."),
                new ChatMessage("user", "And of France?")));  // the latest turn — excluded from the prefix

        assertThat(prefix).isEqualTo("user: Capital of Germany?\nassistant: Berlin.");
    }

    @Test
    void recentTurnsKeepsOnlyTheNewestNNonSystemTurnsBeforeTheLatest() {
        ChatCompletionRequest r = req(
                new ChatMessage("system", "Be concise"),
                new ChatMessage("user", "Q1"),
                new ChatMessage("assistant", "A1"),
                new ChatMessage("user", "Q2"),
                new ChatMessage("assistant", "A2"),
                new ChatMessage("user", "Latest question here"));

        // full prefix is Q1/A1/Q2/A2; the last 2 turns are Q2/A2 (oldest→newest order preserved)
        assertThat(extractor.recentTurns(r, 2)).isEqualTo("user: Q2\nassistant: A2");
        assertThat(extractor.recentTurns(r, 10)).isEqualTo(extractor.conversationPrefix(r)); // N >= prefix
        assertThat(extractor.recentTurns(r, 0)).isEmpty();
    }

    // ── System view (contract scope) ─────────────────────────────────────────────────

    @Test
    void systemTextConcatenatesSystemAndDeveloperInOrder() {
        String sys = extractor.systemText(req(
                new ChatMessage("system", "Be concise"),
                new ChatMessage("user", "Hi"),
                new ChatMessage("developer", "Answer in JSON")));

        assertThat(sys).isEqualTo("Be concise\nAnswer in JSON");
    }

    @Test
    void systemTextIsEmptyWhenNoSystemTurns() {
        assertThat(extractor.systemText(req(new ChatMessage("user", "Hi")))).isEmpty();
    }
}
