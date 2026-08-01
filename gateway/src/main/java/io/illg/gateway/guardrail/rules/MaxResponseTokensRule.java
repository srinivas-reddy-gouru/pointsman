package io.illg.gateway.guardrail.rules;

import io.illg.gateway.guardrail.ParamDescriptor;
import io.illg.gateway.api.dto.ChatCompletionResponse;
import io.illg.gateway.guardrail.AbstractGuardrail;
import io.illg.gateway.guardrail.GuardrailContext;
import io.illg.gateway.guardrail.GuardrailDecision;
import io.illg.gateway.guardrail.GuardrailMode;
import io.illg.gateway.guardrail.Stage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * An OUTPUT-stage guardrail that flags/blocks responses whose {@code usage.total_tokens} exceeds a
 * limit — a backstop against runaway generations. No-op when the provider returns no usage (e.g. Ollama).
 */
@Component
public class MaxResponseTokensRule extends AbstractGuardrail {

    private final int maxTokens;

    public MaxResponseTokensRule(
            @Value("${illg.guardrails.rules.max-response-tokens.enabled:true}") boolean enabled,
            @Value("${illg.guardrails.rules.max-response-tokens.mode:enforce}") String mode,
            @Value("${illg.guardrails.rules.max-response-tokens.max:32768}") int maxTokens) {
        super(enabled, GuardrailMode.parse(mode));
        this.maxTokens = maxTokens;
    }

    @Override public String name() { return "max-response-tokens"; }

    /** UX-4: max is live, tenant MIN-clamped (effectiveIntParam). */
    @Override public java.util.List<ParamDescriptor> paramDescriptors() {
        return java.util.List.of(ParamDescriptor.boundedInt("max", 0, 10_000_000, ParamDescriptor.Clamp.MIN)
                .withDefault(maxTokens));
    }
    @Override public Set<Stage> stages() { return Set.of(Stage.OUTPUT); }
    @Override public int order() { return 100; }

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        ChatCompletionResponse response = ctx.response();
        if (response == null || response.usage() == null) {
            return GuardrailDecision.ALLOW;
        }
        // A context carrying a scope path resolves along it; a null path resolves by string, as always.
        int globalMax = settings() == null ? maxTokens : settings().intParam(name(), "max", maxTokens);
        int liveMax = resolver() == null ? globalMax
                : ctx.scopePath() != null
                ? resolver().effectiveIntParamAt(name(), "max", globalMax, ctx.scopePath(), null)
                : resolver().effectiveIntParam(name(), "max", globalMax, ctx.tenantId());
        int total = response.usage().totalTokens();
        if (total > liveMax) {
            return new GuardrailDecision.Block("guardrail_violation",
                    "response exceeds the " + liveMax + " token limit (" + total + ")");
        }
        return GuardrailDecision.ALLOW;
    }
}
