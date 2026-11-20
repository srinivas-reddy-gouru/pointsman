package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.guardrail.ParamDescriptor;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.guardrail.AbstractGuardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * An OUTPUT-stage guardrail that flags/blocks responses whose {@code usage.completion_tokens} exceeds a
 * limit — a backstop against runaway generations. No-op when the provider returns no usage (e.g. Ollama).
 */
@Component
public class MaxResponseTokensRule extends AbstractGuardrail {

    private final int maxTokens;

    public MaxResponseTokensRule(
            @Value("${pointsman.guardrails.rules.max-response-tokens.enabled:true}") boolean enabled,
            @Value("${pointsman.guardrails.rules.max-response-tokens.mode:enforce}") String mode,
            @Value("${pointsman.guardrails.rules.max-response-tokens.max:32768}") int maxTokens) {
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
        // The prompt has already passed context admission. Charging it here would
        // reject a short answer to a long prompt after the provider was paid.
        // Adapters normalize generated/reasoning usage before this rule runs.
        int generated = response.usage().completionTokens();
        if (generated > liveMax) {
            return new GuardrailDecision.Block("guardrail_violation",
                    "response exceeds the " + liveMax + " generated-token limit (" + generated + ")");
        }
        return GuardrailDecision.ALLOW;
    }
}
