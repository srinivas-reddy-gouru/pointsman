package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.FunctionCall;
import dev.pointsman.gateway.api.dto.ToolCall;
import dev.pointsman.gateway.guardrail.rules.PiiProperties;
import dev.pointsman.gateway.guardrail.rules.PiiRule;
import dev.pointsman.gateway.guardrail.rules.SecretsRule;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T-4: a guardrail that reads only {@code content()} is blind in an agent loop.
 *
 * <p>Rules scanned message content, which WAS the whole message right up until a message could
 * carry a tool call. The interesting text then moves: the model composes
 * {@code function.arguments}, the client replays that assistant message on the next turn, and a
 * secret or a PII value rides through in a field no rule was looking at.
 *
 * <p>Same proxy failure as the rest of this arc — a check derived from a field that stopped
 * covering what it used to cover.
 */
class ToolArgumentScanningTest {

    private static ChatCompletionRequest withToolArguments(String arguments) {
        ChatMessage assistant = new ChatMessage("assistant", null, List.of(), null,
                List.of(new ToolCall("call_1", "function",
                        new FunctionCall("send_email", arguments))),
                null, null);
        return new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", "email the customer"), assistant),
                256, null, false);
    }

    @Test
    @DisplayName("PII hiding in a tool call's arguments is detected, not walked past")
    void piiInsideToolArgumentsIsSeen() {
        var rule = new PiiRule(new PiiProperties(true, "enforce", "block", List.of("EMAIL")));
        var decision = rule.inspect(new GuardrailContext(Stage.INPUT,
                withToolArguments("{\"to\":\"jane@example.com\"}"), null, "_anon"));

        assertThat(decision)
                .as("the address never appears in any content() field - only inside the arguments "
                        + "JSON the model composed, which is exactly where it rides in a loop")
                .isInstanceOf(GuardrailDecision.Block.class);
    }

    @Test
    @DisplayName("a secret hiding in a tool call's arguments is detected")
    void secretsInsideToolArgumentsAreSeen() {
        var rule = new SecretsRule(true, "enforce");
        var decision = rule.inspect(new GuardrailContext(Stage.INPUT,
                withToolArguments("{\"key\":\"sk-ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789abcdef\"}"),
                null, "_anon"));

        assertThat(decision).isInstanceOf(GuardrailDecision.Block.class);
    }

    @Test
    @DisplayName("a REDACTING rule blocks rather than rewriting a JSON argument string")
    void aRedactingRuleRefusesRatherThanCorruptingTheCall() {
        var rule = new PiiRule(new PiiProperties(true, "enforce", "redact", List.of("EMAIL")));
        var decision = rule.inspect(new GuardrailContext(Stage.INPUT,
                withToolArguments("{\"to\":\"jane@example.com\"}"), null, "_anon"));

        // Rewriting inside the arguments string can produce invalid JSON, and what a half-redacted
        // tool call MEANS is a ruling nobody has made. Detection without a safe mutation beats a
        // mutation that corrupts the call - so it refuses, and the message says why.
        assertThat(decision).isInstanceOf(GuardrailDecision.Block.class);
        assertThat(((GuardrailDecision.Block) decision).message())
                .as("the refusal has to explain itself or it reads as an arbitrary rejection")
                .contains("tool call")
                .contains("cannot safely rewrite");
    }

    @Test
    @DisplayName("a tool-role result is scanned as ordinary content, because it is ordinary content")
    void toolRoleResultsAreScannedNormally() {
        ChatCompletionRequest request = new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", "look it up"),
                        new ChatMessage("tool", "the address is jane@example.com", List.of(), null,
                                null, "call_1", "lookup")),
                256, null, false);

        var rule = new PiiRule(new PiiProperties(true, "enforce", "block", List.of("EMAIL")));
        assertThat(rule.inspect(new GuardrailContext(Stage.INPUT, request, null, "_anon")))
                .isInstanceOf(GuardrailDecision.Block.class);
    }

    @Test
    @DisplayName("an ordinary message with no tool call is unaffected")
    void ordinaryMessagesAreUnchanged() {
        ChatCompletionRequest clean = new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", "nothing sensitive here")), 256, null, false);

        var rule = new PiiRule(new PiiProperties(true, "enforce", "redact", List.of("EMAIL")));
        assertThat(rule.inspect(new GuardrailContext(Stage.INPUT, clean, null, "_anon")))
                .isEqualTo(GuardrailDecision.ALLOW);
    }

    @Test
    @DisplayName("GuardrailText joins content and arguments; a message without calls is just content")
    void theHelperIsHonestAboutWhatItReturns() {
        ChatMessage plain = new ChatMessage("user", "hello");
        assertThat(GuardrailText.scannable(plain)).isEqualTo("hello");
        assertThat(GuardrailText.toolArgumentsOf(plain)).isEmpty();
        assertThat(GuardrailText.hasUnrewritableToolArguments(plain)).isFalse();

        ChatMessage withCall = withToolArguments("{\"to\":\"x@y.com\"}").messages().get(1);
        assertThat(GuardrailText.scannable(withCall)).contains("x@y.com");
        assertThat(GuardrailText.hasUnrewritableToolArguments(withCall)).isTrue();
    }
}
