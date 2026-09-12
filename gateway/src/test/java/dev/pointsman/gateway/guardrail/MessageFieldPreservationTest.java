package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.ContentPart;
import dev.pointsman.gateway.api.dto.FunctionCall;
import dev.pointsman.gateway.api.dto.ToolCall;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.guardrail.rules.MutatorRules;
import dev.pointsman.gateway.guardrail.rules.PiiProperties;
import dev.pointsman.gateway.guardrail.rules.PiiRule;
import dev.pointsman.gateway.guardrail.rules.ResponsePiiProperties;
import dev.pointsman.gateway.guardrail.rules.ResponsePiiRule;
import dev.pointsman.gateway.guardrail.rules.WebhookGuardrail;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The MESSAGE-level sibling of {@link MutatorFieldPreservationTest} (September 2026 review, G08).
 * That harness pins that a mutating rule preserves every untouched component of the REQUEST and
 * RESPONSE records - and its own fixture message is built with the two-argument constructor, so
 * the message level was never covered. Six sites rebuilt a changed message with that constructor,
 * which zeroes contentParts, reasoning_content, tool_calls, tool_call_id and name: input PII
 * redaction dropped a request's images, output redaction dropped valid tool calls while leaving
 * finish_reason at tool_calls, a redacted tool result lost the id that made it valid upstream.
 * Inverted from ReviewRedactionProbe and extended to the four sites the reviewer did not probe.
 */
class MessageFieldPreservationTest {

    /** One mutating rule under contract: the message it changes and how to run it. */
    record MessageCase(String name, ChatMessage before, Function<ChatMessage, ChatMessage> mutate,
                       String expectedContent) {
        @Override public String toString() { return name; }
    }

    private static final ToolCall CALL = new ToolCall("call-1", "function",
            new FunctionCall("lookup", "{\"city\":\"Paris\"}"), null);
    private static final String IMAGE = "data:image/png;base64,iVBORw0KGgo=";

    /** Every one of the seven components populated and distinct. */
    private static ChatMessage populated(String role, String content) {
        return new ChatMessage(role, content,
                List.of(ContentPart.text(content), ContentPart.image(IMAGE)),
                "the model's reasoning", List.of(CALL), "call-0", "lookup");
    }

    private static ChatCompletionRequest requestOf(ChatMessage m) {
        return new ChatCompletionRequest("gpt-4o-mini", List.of(m), 100, 0.0, false);
    }

    private static ChatCompletionResponse responseOf(ChatMessage m, String finishReason) {
        return new ChatCompletionResponse("r", "chat.completion", 0, "gpt-4o-mini",
                List.of(new ChatChoice(0, m, finishReason)), new Usage(10, 20, 30));
    }

    static List<MessageCase> mutators() {
        ChatMessage user = populated("user", "Contact bob@example.com about this picture");
        ChatMessage assistant = populated("assistant", "Contact bob@example.com");
        return List.of(
                new MessageCase("pii (input redaction)", user, m -> {
                    var rule = new PiiRule(new PiiProperties(true, "enforce", "redact", List.of("EMAIL")));
                    var d = rule.inspect(new GuardrailContext(Stage.INPUT, requestOf(m), null, "t"));
                    assertThat(d).isInstanceOf(GuardrailDecision.Redact.class);
                    return ((GuardrailDecision.Redact) d).request().messages().get(0);
                }, "Contact [REDACTED_EMAIL] about this picture"),
                new MessageCase("response-pii (output redaction)", assistant, m -> {
                    var rule = new ResponsePiiRule(new ResponsePiiProperties(true, "enforce", List.of("EMAIL")));
                    var d = rule.inspect(new GuardrailContext(Stage.OUTPUT, requestOf(user),
                            responseOf(m, "tool_calls"), "t"));
                    assertThat(d).isInstanceOf(GuardrailDecision.Redact.class);
                    var resp = ((GuardrailDecision.Redact) d).response();
                    assertThat(resp.choices().get(0).finishReason())
                            .as("finish_reason tool_calls survives beside the calls it announces")
                            .isEqualTo("tool_calls");
                    return resp.choices().get(0).message();
                }, "Contact [REDACTED_EMAIL]"),
                new MessageCase("regex-replace", user, m -> {
                    var rule = new MutatorRules.RegexReplaceRule(new MutatorRules.RegexReplaceProperties(
                            true, "enforce", "bob@example\\.com", "[email]"));
                    var d = rule.inspect(new GuardrailContext(Stage.INPUT, requestOf(m), null, "t"));
                    assertThat(d).isInstanceOf(GuardrailDecision.Redact.class);
                    return ((GuardrailDecision.Redact) d).request().messages().get(0);
                }, "Contact [email] about this picture"),
                new MessageCase("add-prefix (first user message)", user, m -> {
                    var rule = new MutatorRules.AddPrefixRule(new MutatorRules.AddPrefixProperties(
                            true, "enforce", "PREFIX: ", "user"));
                    var d = rule.inspect(new GuardrailContext(Stage.INPUT, requestOf(m), null, "t"));
                    assertThat(d).isInstanceOf(GuardrailDecision.Redact.class);
                    return ((GuardrailDecision.Redact) d).request().messages().get(0);
                }, "PREFIX: Contact bob@example.com about this picture"),
                new MessageCase("webhook (external transform, input)", user, m -> {
                    var rule = new WebhookGuardrail(new WebhookGuardrail.WebhookProperties(
                            true, "enforce", "https://hook.example/check", null, null, 1_000, false),
                            (url, hn, hv, body, t) -> """
                                    {"verdict":true,"data":{"count":1},
                                     "transformed":{"messages":[{"role":"user","content":"[externally rewritten]"}]}}""");
                    var d = rule.inspect(new GuardrailContext(Stage.INPUT, requestOf(m), null, "t"));
                    assertThat(d).isInstanceOf(GuardrailDecision.Redact.class);
                    return ((GuardrailDecision.Redact) d).request().messages().get(0);
                }, "[externally rewritten]"),
                new MessageCase("webhook (external transform, output)", assistant, m -> {
                    var rule = new WebhookGuardrail(new WebhookGuardrail.WebhookProperties(
                            true, "enforce", "https://hook.example/check", null, null, 1_000, false),
                            (url, hn, hv, body, t) -> """
                                    {"verdict":true,"transformed":{"choices":["[externally rewritten]"]}}""");
                    var d = rule.inspect(new GuardrailContext(Stage.OUTPUT, requestOf(user),
                            responseOf(m, "tool_calls"), "t"));
                    assertThat(d).isInstanceOf(GuardrailDecision.Redact.class);
                    return ((GuardrailDecision.Redact) d).response().choices().get(0).message();
                }, "[externally rewritten]"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("mutators")
    void aMutatorChangesTheTextAndNothingElse(MessageCase c) {
        ChatMessage after = c.mutate().apply(c.before());
        assertThat(after.content()).as("the text changed as the rule intended").isEqualTo(c.expectedContent());
        assertThat(after.role()).isEqualTo(c.before().role());
        assertThat(after.hasImage()).as("the image part survives a text change").isTrue();
        assertThat(after.contentParts().stream().filter(ContentPart::isText).map(ContentPart::text))
                .as("the text part carries the CHANGED text, never the original beside it")
                .containsExactly(c.expectedContent());
        assertThat(after.reasoningContent()).isEqualTo(c.before().reasoningContent());
        assertThat(after.toolCalls()).as("tool calls survive a text change").isEqualTo(c.before().toolCalls());
        assertThat(after.toolCallId()).as("a tool result keeps the id that makes it valid upstream")
                .isEqualTo(c.before().toolCallId());
        assertThat(after.name()).isEqualTo(c.before().name());
    }
}
