package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.guardrail.ParamDescriptor;
import dev.pointsman.gateway.guardrail.AbstractGuardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Set;

/** Blocks requests with an excessive number of messages (abuse / accidental-loop protection). */
@Component
public class MaxMessagesRule extends AbstractGuardrail {

    private final int max;

    public MaxMessagesRule(
            @Value("${pointsman.guardrails.rules.max-messages.enabled:true}") boolean enabled,
            @Value("${pointsman.guardrails.rules.max-messages.mode:enforce}") String mode,
            @Value("${pointsman.guardrails.rules.max-messages.max:200}") int max) {
        super(enabled, GuardrailMode.parse(mode));
        this.max = max;
    }

    @Override public String name() { return "max-messages"; }

    /** UX-4: max is live, tenant MIN-clamped (effectiveIntParam). */
    @Override public java.util.List<ParamDescriptor> paramDescriptors() {
        return java.util.List.of(ParamDescriptor.boundedInt("max", 0, 1_000_000, ParamDescriptor.Clamp.MIN)
                .withDefault(max));
    }
    @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
    @Override public int order() { return 150; }

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        // P5c: global-effective cap (P5b), then the tenant clamp (min = tighten-only). A context
        // carrying a scope path resolves along it; a null path resolves by string, as always.
        int globalMax = settings() == null ? max : settings().intParam(name(), "max", max);
        int liveMax = resolver() == null ? globalMax
                : ctx.scopePath() != null
                ? resolver().effectiveIntParamAt(name(), "max", globalMax, ctx.scopePath(), null)
                : resolver().effectiveIntParam(name(), "max", globalMax, ctx.tenantId());
        int count = ctx.request().messages().size();
        if (count > liveMax) {
            return new GuardrailDecision.Block("guardrail_violation",
                    "request has " + count + " messages, exceeding the limit of " + liveMax);
        }
        return GuardrailDecision.ALLOW;
    }
}
