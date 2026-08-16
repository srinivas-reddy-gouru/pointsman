package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.guardrail.rules.MistralModerationGuardrail;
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
 * GR-6 vendor 2 unit pins ({@code mistral-moderation}) — the template instantiated, with the
 * vendor-specific difference pinned hard: <b>Mistral returns no top-level {@code flagged}</b>, so
 * the verdict is derived any-category-true, and a response missing {@code results[0].categories}
 * is malformed (couldn't-run), never a pass.
 */
class MistralModerationGuardrailTest {

    private static GuardrailContext input(String content) {
        return new GuardrailContext(Stage.INPUT, new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", content)), 64, 0.0, false, "flex"), null, "tenant-1");
    }

    private static MistralModerationGuardrail rule(ExternalCallTransport transport) {
        return new MistralModerationGuardrail(new MistralModerationGuardrail.MistralModerationProperties(
                true, "enforce", "https://api.mistral.example/v1/moderations",
                "SENTINEL-MISTRAL-KEY-888", "mistral-moderation-latest", 500), transport);
    }

    @Test
    @DisplayName("the derived verdict, both directions: any-category-true blocks generically; all-false passes")
    void derivedVerdictBothDirections() {
        var flagged = rule((u, hn, hv, b, t) -> """
                {"results":[{"categories":{"hate_and_discrimination":true,"violence_and_threats":false}}]}""")
                .inspect(input("bad"));
        assertThat(flagged).isInstanceOf(GuardrailDecision.Block.class);
        assertThat(((GuardrailDecision.Block) flagged).message())
                .isEqualTo("blocked by mistral-moderation guardrail")
                .doesNotContain("hate_and_discrimination");

        assertThat(rule((u, hn, hv, b, t) -> """
                {"results":[{"categories":{"hate_and_discrimination":false,"violence_and_threats":false}}]}""")
                .inspect(input("fine"))).isEqualTo(GuardrailDecision.ALLOW);
    }

    @Test
    @DisplayName("the outbound request names the input array and the configured model")
    void outboundNamesInputAndModel() {
        AtomicReference<String> sent = new AtomicReference<>();
        AtomicReference<String> auth = new AtomicReference<>();
        rule((u, hn, hv, body, t) -> {
            sent.set(body);
            auth.set(hv);
            return "{\"results\":[{\"categories\":{}}]}";
        }).inspect(input("moderate this"));

        assertThat(sent.get()).contains("\"input\":[\"moderate this\"]").contains("mistral-moderation-latest");
        assertThat(auth.get()).isEqualTo("Bearer SENTINEL-MISTRAL-KEY-888");
    }

    @Test
    @DisplayName("missing results[0].categories is malformed (Mistral has no flagged field — categories IS the verdict) — couldn't-run, never a pass")
    void missingCategoriesIsCouldntRun() {
        assertThatThrownBy(() -> rule((u, hn, hv, b, t) -> "not json").inspect(input("x")))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> rule((u, hn, hv, b, t) -> "{\"results\":[{}]}").inspect(input("x")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("categories");
        assertThatThrownBy(() -> rule((u, hn, hv, b, t) -> {
            throw new IllegalStateException("external call failed: SocketTimeoutException");
        }).inspect(input("x")))
                .satisfies(e -> assertThat(String.valueOf(e.getMessage()))
                        .doesNotContain("SENTINEL-MISTRAL-KEY-888"));
    }

    @Test
    @DisplayName("flagged category names land capped in audit — and the audit detail never carries the credential (surface 5)")
    void categoriesCappedToAuditWithoutTheCredential() {
        GuardrailAuditor auditor = mock(GuardrailAuditor.class);
        MistralModerationGuardrail r = rule((u, hn, hv, b, t) -> """
                {"results":[{"categories":{"pii":true,"selfharm":true}}]}""");
        r.setGuardrailAuditor(auditor);
        r.inspect(input("bad"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> detail = ArgumentCaptor.forClass(Map.class);
        verify(auditor).record(eq("tenant-1"), eq("mistral-moderation"), eq("input"),
                eq("moderation_categories"), any(), detail.capture());
        String cats = String.valueOf(detail.getValue().get("categories"));
        assertThat(cats).contains("pii").contains("selfharm");
        assertThat(cats.length()).isLessThanOrEqualTo(200);
        assertThat(detail.getValue().values())
                .as("the audit sweep, from birth (the vendor-1 review catch)")
                .noneMatch(v -> String.valueOf(v).contains("SENTINEL-MISTRAL-KEY-888"));
    }
}
