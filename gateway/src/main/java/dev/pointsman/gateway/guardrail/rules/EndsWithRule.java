package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.guardrail.ParamDescriptor;
import dev.pointsman.gateway.guardrail.AbstractGuardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Set;

/**
 * GR-3 Pack 1 — {@code ends-with}: fires when the LAST message's content ends with the configured
 * suffix (case-insensitive, trailing whitespace ignored). Inherently positional — the one Pack-1
 * check that reads the last message rather than the full conversation, because "ends with" has no
 * full-conversation meaning. {@code not} inverts: fire when it does NOT end with the suffix (the
 * "must end with" enforcement). Ruling G-C: ships {@code enabled:false}.
 */
@Component
public class EndsWithRule extends AbstractGuardrail {

    /** {@code pointsman.guardrails.rules.ends-with}. */
    @ConfigurationProperties("pointsman.guardrails.rules.ends-with")
    public record EndsWithProperties(Boolean enabled, String mode, String suffix, Boolean not) {
        public EndsWithProperties {
            if (enabled == null) enabled = false;
            if (mode == null || mode.isBlank()) mode = "enforce";
            if (suffix == null) suffix = "";
            if (not == null) not = false;
        }
    }

    private final String bootSuffix;
    private final boolean bootNot;

    public EndsWithRule(EndsWithProperties props) {
        super(props.enabled(), GuardrailMode.parse(props.mode()));
        this.bootSuffix = props.suffix();
        this.bootNot = props.not();
    }

    @Override public String name() { return "ends-with"; }

    /** UX-4: both live. */
    @Override public java.util.List<ParamDescriptor> paramDescriptors() {
        return java.util.List.of(ParamDescriptor.string("suffix").withDefault(bootSuffix),
                ParamDescriptor.bool("not").withDefault(bootNot));
    }
    @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
    @Override public int order() { return 170; }

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        String suffix = settings() == null ? bootSuffix : settings().stringParam(name(), "suffix", bootSuffix);
        if (suffix.isBlank()) {
            return GuardrailDecision.ALLOW;
        }
        boolean not = settings() == null ? bootNot : settings().boolParam(name(), "not", bootNot);
        String last = TextChecks.last(ctx.request().messages())
                .stripTrailing().toLowerCase(Locale.ROOT);
        boolean holds = last.endsWith(suffix.toLowerCase(Locale.ROOT));
        if (holds != not) {
            return new GuardrailDecision.Block("guardrail_violation",
                    "last message " + (not ? "does not end" : "ends") + " with the configured suffix");
        }
        return GuardrailDecision.ALLOW;
    }
}
