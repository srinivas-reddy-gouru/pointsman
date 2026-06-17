package io.illg.gateway.guardrail.rules;

import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.guardrail.AbstractGuardrail;
import io.illg.gateway.guardrail.GuardrailContext;
import io.illg.gateway.guardrail.GuardrailDecision;
import io.illg.gateway.guardrail.GuardrailMode;
import io.illg.gateway.guardrail.Stage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * Blocks requests whose total prompt size (chars across all messages) exceeds a limit — cost and
 * abuse protection before any provider call. Default 400,000 chars (~100k tokens).
 */
@Component
public class MaxPromptLengthRule extends AbstractGuardrail {

    private final int maxChars;

    public MaxPromptLengthRule(
            @Value("${illg.guardrails.rules.max-prompt-length.enabled:true}") boolean enabled,
            @Value("${illg.guardrails.rules.max-prompt-length.mode:enforce}") String mode,
            @Value("${illg.guardrails.rules.max-prompt-length.max-chars:400000}") int maxChars) {
        super(enabled, GuardrailMode.parse(mode));
        this.maxChars = maxChars;
    }

    @Override public String name() { return "max-prompt-length"; }
    @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
    @Override public int order() { return 100; }

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        int total = 0;
        for (ChatMessage m : ctx.request().messages()) {
            if (m.content() != null) {
                total += m.content().length();
            }
        }
        if (total > maxChars) {
            return new GuardrailDecision.Block("guardrail_violation",
                    "prompt exceeds the " + maxChars + " character limit (" + total + ")");
        }
        return GuardrailDecision.ALLOW;
    }
}
