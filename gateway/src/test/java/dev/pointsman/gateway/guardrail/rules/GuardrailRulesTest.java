package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.Stage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for the v0.1 rules: {@link SecretsRule}, {@link MaxResponseTokensRule}. */
class GuardrailRulesTest {

    private static GuardrailContext input(String... contents) {
        ChatMessage[] msgs = new ChatMessage[contents.length];
        for (int i = 0; i < contents.length; i++) {
            msgs[i] = new ChatMessage("user", contents[i]);
        }
        ChatCompletionRequest req = new ChatCompletionRequest("gpt-4o-mini", List.of(msgs), 256, null, false);
        return new GuardrailContext(Stage.INPUT, req, null, "_anon");
    }

    private static GuardrailContext output(Integer completionTokens) {
        return output(completionTokens == null ? null : new Usage(1, completionTokens, 1 + completionTokens));
    }

    private static GuardrailContext output(Usage usage) {
        ChatCompletionResponse resp = new ChatCompletionResponse("id", "chat.completion", 1L, "gpt-4o-mini",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "hi"), "stop")), usage);
        ChatCompletionRequest req = new ChatCompletionRequest("gpt-4o-mini", List.of(new ChatMessage("user", "x")), 256, null, false);
        return new GuardrailContext(Stage.OUTPUT, req, resp, "_anon");
    }

    // ── SecretsRule ────────────────────────────────────────────────────────────────

    @Test
    void secretsRuleBlocksCredentialsAndNamesTheTypeNotTheValue() {
        SecretsRule rule = new SecretsRule(true, "enforce");
        GuardrailDecision d = rule.inspect(input("here is my key sk-proj-ABCDEFGHIJKLMNOPQRSTUVWX please use it"));
        assertThat(d).isInstanceOf(GuardrailDecision.Block.class);
        GuardrailDecision.Block b = (GuardrailDecision.Block) d;
        assertThat(b.message()).contains("openai-api-key");
        assertThat(b.message()).doesNotContain("sk-proj-ABCDEFGHIJKLMNOPQRSTUVWX"); // never echo the secret
    }

    @Test
    void secretsRuleAllowsCleanPrompts() {
        SecretsRule rule = new SecretsRule(true, "enforce");
        assertThat(rule.inspect(input("What is the capital of France?"))).isEqualTo(GuardrailDecision.ALLOW);
    }

    // ── MaxResponseTokensRule ──────────────────────────────────────────────────────

    @Test
    void maxResponseTokensBlocksOverLimitAllowsUnderAndIgnoresMissingUsage() {
        MaxResponseTokensRule rule = new MaxResponseTokensRule(true, "enforce", 100);
        assertThat(rule.inspect(output(200))).isInstanceOf(GuardrailDecision.Block.class);
        assertThat(rule.inspect(output(50))).isEqualTo(GuardrailDecision.ALLOW);
        assertThat(rule.inspect(output((Usage) null))).isEqualTo(GuardrailDecision.ALLOW); // e.g. Ollama, no usage
    }

    @Test
    void responseLimitDoesNotChargeThePromptAgainstGeneratedTokens() {
        MaxResponseTokensRule rule = new MaxResponseTokensRule(true, "enforce", 100);
        // Live long-context regression: prompt + a one-token answer exceeded the
        // default output rule, after the provider had already incurred the spend.
        assertThat(rule.inspect(output(new Usage(46_952, 1, 46_953))))
                .isEqualTo(GuardrailDecision.ALLOW);
        assertThat(rule.inspect(output(new Usage(46_952, 100, 47_052))))
                .isEqualTo(GuardrailDecision.ALLOW);
        assertThat(rule.inspect(output(new Usage(46_952, 101, 47_053))))
                .isInstanceOf(GuardrailDecision.Block.class);
    }

    // ── edge cases (null/empty content, role coverage, boundaries) ──────────────────

    private static GuardrailContext inputMsgs(ChatMessage... msgs) {
        return new GuardrailContext(Stage.INPUT,
                new ChatCompletionRequest("gpt-4o-mini", List.of(msgs), 256, null, false), null, "_anon");
    }

    @Test
    void secretsRuleScansEveryRoleAndToleratesNullContent() {
        SecretsRule rule = new SecretsRule(true, "enforce");
        // a secret pasted into a SYSTEM message is still caught (not just user turns)
        assertThat(rule.inspect(inputMsgs(
                new ChatMessage("system", "use key sk-proj-ABCDEFGHIJKLMNOPQRSTUVWX"),
                new ChatMessage("user", "hi"))))
                .isInstanceOf(GuardrailDecision.Block.class);
        // null content must not NPE
        assertThat(rule.inspect(inputMsgs(new ChatMessage("user", null)))).isEqualTo(GuardrailDecision.ALLOW);
    }
}
