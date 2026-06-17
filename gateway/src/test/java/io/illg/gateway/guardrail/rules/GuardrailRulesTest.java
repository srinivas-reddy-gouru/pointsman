package io.illg.gateway.guardrail.rules;

import io.illg.gateway.api.dto.ChatChoice;
import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.api.dto.Usage;
import io.illg.gateway.guardrail.GuardrailContext;
import io.illg.gateway.guardrail.GuardrailDecision;
import io.illg.gateway.guardrail.Stage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for the v0.1 rules: {@link MaxPromptLengthRule}, {@link SecretsRule}, {@link MaxResponseTokensRule}. */
class GuardrailRulesTest {

    private static GuardrailContext input(String... contents) {
        ChatMessage[] msgs = new ChatMessage[contents.length];
        for (int i = 0; i < contents.length; i++) {
            msgs[i] = new ChatMessage("user", contents[i]);
        }
        ChatCompletionRequest req = new ChatCompletionRequest("gpt-4o-mini", List.of(msgs), 256, null, false);
        return new GuardrailContext(Stage.INPUT, req, null, "_anon");
    }

    private static GuardrailContext output(Integer totalTokens) {
        Usage usage = totalTokens == null ? null : new Usage(1, totalTokens, totalTokens);
        ChatCompletionResponse resp = new ChatCompletionResponse("id", "chat.completion", 1L, "gpt-4o-mini",
                List.of(new ChatChoice(0, new ChatMessage("assistant", "hi"), "stop")), usage);
        ChatCompletionRequest req = new ChatCompletionRequest("gpt-4o-mini", List.of(new ChatMessage("user", "x")), 256, null, false);
        return new GuardrailContext(Stage.OUTPUT, req, resp, "_anon");
    }

    // ── MaxPromptLengthRule ────────────────────────────────────────────────────────

    @Test
    void maxPromptLengthBlocksOverTheLimitAndAllowsUnder() {
        MaxPromptLengthRule rule = new MaxPromptLengthRule(true, "enforce", 10);
        assertThat(rule.inspect(input("0123456789X"))).isInstanceOf(GuardrailDecision.Block.class); // 11 chars
        assertThat(rule.inspect(input("short"))).isEqualTo(GuardrailDecision.ALLOW);
        // summed across messages
        assertThat(rule.inspect(input("123456", "78901"))).isInstanceOf(GuardrailDecision.Block.class); // 11 total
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
        assertThat(rule.inspect(output(null))).isEqualTo(GuardrailDecision.ALLOW); // e.g. Ollama, no usage
    }

    // ── edge cases (null/empty content, role coverage, boundaries) ──────────────────

    private static GuardrailContext inputMsgs(ChatMessage... msgs) {
        return new GuardrailContext(Stage.INPUT,
                new ChatCompletionRequest("gpt-4o-mini", List.of(msgs), 256, null, false), null, "_anon");
    }

    @Test
    void maxPromptLengthIsInclusiveAtTheLimitAndCountsNullAsZero() {
        MaxPromptLengthRule rule = new MaxPromptLengthRule(true, "enforce", 10);
        assertThat(rule.inspect(input("0123456789"))).isEqualTo(GuardrailDecision.ALLOW);      // exactly 10
        assertThat(rule.inspect(input("0123456789X"))).isInstanceOf(GuardrailDecision.Block.class); // 11
        assertThat(rule.inspect(inputMsgs(new ChatMessage("user", null)))).isEqualTo(GuardrailDecision.ALLOW);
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
