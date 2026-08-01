package io.illg.gateway.guardrail.rules;

import io.illg.gateway.guardrail.ParamDescriptor;
import io.illg.gateway.guardrail.AbstractGuardrail;
import io.illg.gateway.guardrail.GuardrailContext;
import io.illg.gateway.guardrail.GuardrailDecision;
import io.illg.gateway.guardrail.GuardrailMode;
import io.illg.gateway.guardrail.Stage;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Restricts which models a client may call to an operator allowlist (case-insensitive, exact match).
 * Empty allowlist = no restriction (allow all). Runs first in the chain (cheapest check).
 */
@Component
public class AllowedModelsRule extends AbstractGuardrail {

    private final Set<String> allowed;

    public AllowedModelsRule(AllowedModelsProperties props) {
        super(props.enabled(), GuardrailMode.parse(props.mode()));
        Set<String> set = new HashSet<>();
        for (String m : props.models()) {
            if (m != null && !m.isBlank()) {
                set.add(m.trim().toLowerCase(Locale.ROOT));
            }
        }
        this.allowed = Set.copyOf(set);
    }

    @Override public String name() { return "allowed-models"; }

    /** UX-4: declared beside the read path (models: live stringSet, INTERSECTION-clamped - P5c's ruled set clamp). */
    @Override public java.util.List<ParamDescriptor> paramDescriptors() {
        return java.util.List.of(ParamDescriptor.stringSet("models", null, ParamDescriptor.Clamp.INTERSECTION)
                .withDefault(java.util.List.copyOf(allowed)));
    }
    @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
    @Override public int order() { return 50; }

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        // P5b: the allow-list is live DB-truth (boot Set is the fallback when no row exists).
        // A context carrying a scope path resolves along it; a null path resolves by string, as always.
        Set<String> globalSet = settings() == null ? allowed
                : settings().stringSetParam(name(), "models", allowed);
        Set<String> live = resolver() == null ? globalSet
                : ctx.scopePath() != null
                ? resolver().effectiveStringSetParamAt(name(), "models", globalSet, ctx.scopePath())
                : resolver().effectiveStringSetParam(name(), "models", globalSet, ctx.tenantId());
        if (live.isEmpty()) {
            return GuardrailDecision.ALLOW; // no allowlist configured → no restriction
        }
        String model = ctx.request().model();
        if (model == null || !live.contains(model.trim().toLowerCase(Locale.ROOT))) {
            return new GuardrailDecision.Block("guardrail_violation",
                    "model '" + model + "' is not in the allowed-models list");
        }
        return GuardrailDecision.ALLOW;
    }
}
