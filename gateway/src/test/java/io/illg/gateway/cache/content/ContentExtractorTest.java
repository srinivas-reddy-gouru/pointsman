package io.illg.gateway.cache.content;

import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.cache.Modality;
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
    void whitespaceIsCollapsedButCaseAndPunctuationPreserved() {
        var parts = extractor.extract(req(new ChatMessage("user", "  Hello   World!  ")));
        assertThat(((ContentPart.TextPart) parts.get(0)).text()).isEqualTo("user: Hello World!");
    }

    @Test
    void nullContentBecomesEmpty() {
        var parts = extractor.extract(req(new ChatMessage("user", null)));
        assertThat(((ContentPart.TextPart) parts.get(0)).text()).isEqualTo("user:");
    }
}
