package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.guardrail.rules.OpenAiModerationGuardrail;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * GR-6 vendor 1 unit pins ({@code openai-moderation}) — deterministic fake transports:
 * verdict both directions; the outbound request names the input + configured model (the
 * mapping-on-the-outbound pin); malformed → GR-1's path, never a pass; flagged categories go
 * capped to audit and NEVER into the wire message; the bearer credential reaches the transport
 * and no exception message.
 */
class OpenAiModerationGuardrailTest {

    private static ChatCompletionRequest req(String content) {
        return new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", content)), 64, 0.0, false, "flex");
    }

    private static GuardrailContext input(String content) {
        return new GuardrailContext(Stage.INPUT, req(content), null, "tenant-1");
    }

    private static OpenAiModerationGuardrail rule(ExternalCallTransport transport) {
        return new OpenAiModerationGuardrail(new OpenAiModerationGuardrail.OpenAiModerationProperties(
                true, "enforce", "https://api.openai.example/v1/moderations",
                "SENTINEL-MOD-KEY-777", "omni-moderation-latest", 500), transport);
    }

    @Test
    @DisplayName("verdict both directions: flagged blocks with OUR generic envelope; clean passes")
    void verdictBothDirections() {
        var flagged = rule((u, hn, hv, b, t) -> """
                {"results":[{"flagged":true,"categories":{"violence":true,"hate":false}}]}""")
                .inspect(input("bad stuff"));
        assertThat(flagged).isInstanceOf(GuardrailDecision.Block.class);
        assertThat(((GuardrailDecision.Block) flagged).message())
                .isEqualTo("blocked by openai-moderation guardrail")
                .doesNotContain("violence");   // vendor taxonomy never on our wire

        assertThat(rule((u, hn, hv, b, t) -> """
                {"results":[{"flagged":false,"categories":{"violence":false}}]}""")
                .inspect(input("fine")))
                .isEqualTo(GuardrailDecision.ALLOW);
    }

    @Test
    @DisplayName("the outbound request names the input and the configured model (mapping-on-the-outbound)")
    void outboundNamesInputAndModel() {
        AtomicReference<String> sent = new AtomicReference<>();
        AtomicReference<String> auth = new AtomicReference<>();
        rule((u, hn, hv, body, t) -> {
            sent.set(body);
            auth.set(hv);
            return "{\"results\":[{\"flagged\":false}]}";
        }).inspect(input("moderate this text"));

        assertThat(sent.get()).contains("moderate this text").contains("omni-moderation-latest");
        assertThat(auth.get()).as("the ONE place the credential goes")
                .isEqualTo("Bearer SENTINEL-MOD-KEY-777");
    }

    @Test
    @DisplayName("malformed responses are couldn't-run (GR-1's path), never a pass")
    void malformedIsCouldntRun() {
        assertThatThrownBy(() -> rule((u, hn, hv, b, t) -> "not json").inspect(input("x")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> rule((u, hn, hv, b, t) -> "{\"results\":[]}").inspect(input("x")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("flagged");
        assertThatThrownBy(() -> rule((u, hn, hv, b, t) -> {
            throw new IllegalStateException("external call failed: SocketTimeoutException");
        }).inspect(input("x")))
                .satisfies(e -> assertThat(String.valueOf(e.getMessage()))
                        .doesNotContain("SENTINEL-MOD-KEY-777"));
    }

    @Test
    @DisplayName("the flagged category names land capped in audit — evidence bounded, never on the wire")
    void categoriesCappedToAudit() {
        GuardrailAuditor auditor = mock(GuardrailAuditor.class);
        OpenAiModerationGuardrail r = rule((u, hn, hv, b, t) -> """
                {"results":[{"flagged":true,"categories":{"violence":true,"harassment":true}}]}""");
        r.setGuardrailAuditor(auditor);
        r.inspect(input("bad"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> detail = ArgumentCaptor.forClass(Map.class);
        verify(auditor).record(eq("tenant-1"), eq("openai-moderation"), eq("input"),
                eq("moderation_categories"), any(), detail.capture());
        String cats = String.valueOf(detail.getValue().get("categories"));
        assertThat(cats).contains("violence").contains("harassment");
        assertThat(cats.length()).isLessThanOrEqualTo(200);
    }
}
