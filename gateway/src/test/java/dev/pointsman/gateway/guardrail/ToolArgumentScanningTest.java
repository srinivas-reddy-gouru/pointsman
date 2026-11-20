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
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.guardrail.rules.AzureContentSafetyGuardrail;
import dev.pointsman.gateway.guardrail.rules.MistralModerationGuardrail;
import dev.pointsman.gateway.guardrail.rules.OpenAiModerationGuardrail;
import dev.pointsman.gateway.guardrail.rules.ResponseBlockedPatternProperties;
import dev.pointsman.gateway.guardrail.rules.ResponseBlockedPatternRule;
import dev.pointsman.gateway.guardrail.rules.ResponsePiiProperties;
import dev.pointsman.gateway.guardrail.rules.ResponsePiiRule;
import java.util.concurrent.atomic.AtomicReference;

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

    // -- Review finding 8.6: the OUTPUT side, and the external vendors on both sides ----------

    /** An assistant answer that is ONLY a tool call: content null, the text in the arguments. */
    private static ChatCompletionResponse toolCallOnlyAnswer(String arguments) {
        ChatMessage assistant = new ChatMessage("assistant", null, List.of(), null,
                List.of(new ToolCall("call_1", "function",
                        new FunctionCall("send_email", arguments))),
                null, null);
        return new ChatCompletionResponse("id", "chat.completion", 1L, "gpt-4o-mini",
                List.of(new ChatChoice(0, assistant, "tool_calls")), null);
    }

    private static GuardrailContext output(ChatCompletionResponse response) {
        return new GuardrailContext(Stage.OUTPUT, new ChatCompletionRequest("gpt-4o-mini",
                List.of(new ChatMessage("user", "email the customer")), 256, null, false),
                response, "_anon");
    }

    private static final String HARM = "HARMFUL TEXT THE MODEL COMPOSED INTO ITS ARGUMENTS";

    @Test
    @DisplayName("8.6: an output pattern rule sees inside the tool call's arguments")
    void anOutputPatternRuleSeesInsideToolArguments() {
        var rule = new ResponseBlockedPatternRule(new ResponseBlockedPatternProperties(
                true, "enforce", List.of("sk-[A-Za-z0-9]{20,}")));
        var decision = rule.inspect(output(toolCallOnlyAnswer(
                "{\"key\":\"sk-ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789abcdef\"}")));
        assertThat(decision)
                .as("content() is null on a tool-call-only answer; the secret is in the arguments")
                .isInstanceOf(GuardrailDecision.Block.class);
    }

    @Test
    @DisplayName("8.6: an output PII rule blocks rather than rewriting a tool call's arguments")
    void anOutputPiiRuleBlocksRatherThanRewritingToolArguments() {
        var rule = new ResponsePiiRule(new ResponsePiiProperties(true, "enforce", List.of("EMAIL")));
        var decision = rule.inspect(output(toolCallOnlyAnswer("{\"to\":\"jane@example.com\"}")));
        // The same ruling the input rule carries: redaction inside a JSON argument string is not
        // offered, because a half-redacted call may be invalid JSON and what it means is unruled.
        assertThat(decision).isInstanceOf(GuardrailDecision.Block.class);
        assertThat(((GuardrailDecision.Block) decision).message())
                .contains("tool call").contains("cannot safely rewrite");
    }

    @Test
    @DisplayName("8.6: OpenAI moderation is CALLED on a tool-call-only answer, with the arguments")
    void openAiModerationScoresToolArgumentsOnOutput() {
        AtomicReference<String> sent = new AtomicReference<>();
        var rule = new OpenAiModerationGuardrail(new OpenAiModerationGuardrail.OpenAiModerationProperties(
                true, "enforce", "https://api.openai.example/v1/moderations",
                "SENTINEL-MOD-KEY-777", "omni-moderation-latest", 500),
                (u, hn, hv, body, t) -> {
                    sent.set(body);
                    return "{\"results\":[{\"flagged\":false,\"categories\":{}}]}";
                });
        rule.inspect(output(toolCallOnlyAnswer("{\"body\":\"" + HARM + "\"}")));
        assertThat(sent.get())
                .as("before the fix the text was blank and the API was never called")
                .isNotNull().contains(HARM);
    }

    @Test
    @DisplayName("8.6: Mistral moderation is CALLED on a tool-call-only answer, with the arguments")
    void mistralModerationScoresToolArgumentsOnOutput() {
        AtomicReference<String> sent = new AtomicReference<>();
        var rule = new MistralModerationGuardrail(new MistralModerationGuardrail.MistralModerationProperties(
                true, "enforce", "https://api.mistral.example/v1/moderations",
                "SENTINEL-MISTRAL-KEY-888", "mistral-moderation-latest", 500),
                (u, hn, hv, body, t) -> {
                    sent.set(body);
                    return "{\"results\":[{\"categories\":{\"violence_and_threats\":false}}]}";
                });
        rule.inspect(output(toolCallOnlyAnswer("{\"body\":\"" + HARM + "\"}")));
        assertThat(sent.get()).isNotNull().contains(HARM);
    }

    @Test
    @DisplayName("8.6: Azure Content Safety analyzes a tool-call-only answer, with the arguments")
    void azureContentSafetyScoresToolArgumentsOnOutput() {
        AtomicReference<String> analyzed = new AtomicReference<>();
        var rule = new AzureContentSafetyGuardrail(new AzureContentSafetyGuardrail.AzureContentSafetyProperties(
                true, "enforce", "https://acs.example.cognitive.azure.example",
                "SENTINEL-AZURE-KEY-777", 500),
                (url, hn, hv, body, t) -> {
                    if (url.contains(":analyze")) {
                        analyzed.set(body);
                        return "{\"categoriesAnalysis\":[{\"category\":\"Violence\",\"severity\":0}]}";
                    }
                    return "{\"userPromptAnalysis\":{\"attackDetected\":false},\"documentsAnalysis\":[]}";
                });
        rule.inspect(output(toolCallOnlyAnswer("{\"body\":\"" + HARM + "\"}")));
        assertThat(analyzed.get()).isNotNull().contains(HARM);
    }

    @Test
    @DisplayName("8.6: on INPUT an external vendor sees the echoed tool call of turn two")
    void externalInputRulesSeeAnEchoedToolCallOnTurnTwo() {
        AtomicReference<String> sent = new AtomicReference<>();
        var rule = new OpenAiModerationGuardrail(new OpenAiModerationGuardrail.OpenAiModerationProperties(
                true, "enforce", "https://api.openai.example/v1/moderations",
                "SENTINEL-MOD-KEY-777", "omni-moderation-latest", 500),
                (u, hn, hv, body, t) -> {
                    sent.set(body);
                    return "{\"results\":[{\"flagged\":false,\"categories\":{}}]}";
                });
        rule.inspect(new GuardrailContext(Stage.INPUT,
                withToolArguments("{\"body\":\"" + HARM + "\"}"), null, "_anon"));
        assertThat(sent.get())
                .as("TextChecks.joined mapped content() only, so the replayed assistant call was invisible")
                .isNotNull().contains(HARM);
    }
}
