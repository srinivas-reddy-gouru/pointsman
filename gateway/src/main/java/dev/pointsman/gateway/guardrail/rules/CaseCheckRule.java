package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.guardrail.ParamDescriptor;
import dev.pointsman.gateway.guardrail.AbstractGuardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * GR-3 Pack 1 — {@code case-check}: fires when EVERY alphabetic character in the full conversation
 * is the configured casing ({@code casing: upper|lower} — the Portkey all-uppercase/all-lowercase
 * pair as one rule with a param; a text with no letters never fires). The classic use is
 * enforce-against-shouting ({@code upper} + ENFORCE blocks all-caps prompts). {@code not} inverts:
 * fire when the text is NOT uniformly that casing. Ruling G-C: ships {@code enabled:false}.
 */
@Component
public class CaseCheckRule extends AbstractGuardrail {

    /** {@code pointsman.guardrails.rules.case-check}. */
    @ConfigurationProperties("pointsman.guardrails.rules.case-check")
    public record CaseCheckProperties(Boolean enabled, String mode, String casing, Boolean not) {
        public CaseCheckProperties {
            if (enabled == null) enabled = false;
            if (mode == null || mode.isBlank()) mode = "enforce";
            if (casing == null || casing.isBlank()) casing = "upper";
            if (not == null) not = false;
        }
    }

    private final String bootCasing;
    private final boolean bootNot;

    public CaseCheckRule(CaseCheckProperties props) {
        super(props.enabled(), GuardrailMode.parse(props.mode()));
        this.bootCasing = props.casing();
        this.bootNot = props.not();
    }

    @Override public String name() { return "case-check"; }

    /** UX-4: casing is a closed enum (unknown members previously accepted blindly). */
    @Override public java.util.List<ParamDescriptor> paramDescriptors() {
        return java.util.List.of(ParamDescriptor.enumOf("casing", java.util.List.of("upper", "lower")).withDefault(bootCasing),
                ParamDescriptor.bool("not").withDefault(bootNot));
    }
    @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
    @Override public int order() { return 140; }

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        String casing = settings() == null ? bootCasing : settings().stringParam(name(), "casing", bootCasing);
        boolean not = settings() == null ? bootNot : settings().boolParam(name(), "not", bootNot);

        String text = TextChecks.joined(ctx.request().messages());
        boolean sawLetter = false;
        boolean uniform = true;
        for (int i = 0; i < text.length() && uniform; i++) {
            char c = text.charAt(i);
            if (Character.isLetter(c)) {
                sawLetter = true;
                uniform = "lower".equalsIgnoreCase(casing) ? Character.isLowerCase(c) : Character.isUpperCase(c);
            }
        }
        boolean holds = sawLetter && uniform;   // no letters → never "all-<casing>"
        if (holds != not) {
            return new GuardrailDecision.Block("guardrail_violation",
                    "prompt " + (not ? "is not" : "is") + " uniformly " + casing + "-case");
        }
        return GuardrailDecision.ALLOW;
    }
}
