package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.guardrail.ParamDescriptor;
import dev.pointsman.gateway.guardrail.AbstractGuardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * GR-3 Pack 1 — {@code contains}: fires when the configured word condition HOLDS over the full
 * conversation (case-insensitive substring per word). {@code operator}: {@code any} (default — at
 * least one word present), {@code all} (every word present), {@code none} (no word present —
 * equivalent to {@code not}+{@code any}, shipped for Portkey parity). {@code not} inverts the fire
 * condition, turning a blocklist into a require-list ("fire unless the condition holds").
 *
 * <p>Ruling G-C: ships {@code enabled:false} — configured-nothing behaves byte-identically.
 * The words are OPERATOR config, not caller content; the block message still never echoes the
 * matched text, only the rule's name and operator.
 */
@Component
public class ContainsRule extends AbstractGuardrail {

    private final Set<String> bootWords;
    private final String bootOperator;
    private final boolean bootNot;

    public ContainsRule(ContainsProperties props) {
        super(props.enabled(), GuardrailMode.parse(props.mode()));
        Set<String> w = new LinkedHashSet<>();
        props.words().forEach(x -> {
            if (x != null && !x.isBlank()) {
                w.add(x.trim().toLowerCase(Locale.ROOT));
            }
        });
        this.bootWords = Set.copyOf(w);
        this.bootOperator = props.operator();
        this.bootNot = props.not();
    }

    @Override public String name() { return "contains"; }

    /** UX-4: all live; operator is a closed enum (unknown members previously fell silently to "any"). */
    @Override public java.util.List<ParamDescriptor> paramDescriptors() {
        return java.util.List.of(ParamDescriptor.stringSet("words").withDefault(java.util.List.copyOf(bootWords)),
                ParamDescriptor.enumOf("operator", java.util.List.of("any", "all", "none")).withDefault(bootOperator),
                ParamDescriptor.bool("not").withDefault(bootNot));
    }
    @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
    @Override public int order() { return 160; }

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        Set<String> words = settings() == null ? bootWords
                : settings().stringSetParam(name(), "words", bootWords);
        if (words.isEmpty()) {
            return GuardrailDecision.ALLOW;   // nothing configured → no-op (never fire on emptiness)
        }
        // Normalized like every other enum read path — an off-case stored value honors the named
        // operator instead of silently falling to "any" (UX-4: the vocabulary closes on both sides).
        String operator = liveString("operator", bootOperator).trim().toLowerCase(Locale.ROOT);
        boolean not = liveBool("not", bootNot);

        String text = TextChecks.joined(ctx.request().messages()).toLowerCase(Locale.ROOT);
        long present = words.stream().filter(text::contains).count();
        boolean holds = switch (operator) {
            case "all" -> present == words.size();
            case "none" -> present == 0;
            default -> present > 0;   // "any"
        };
        if (holds != not) {   // holds XOR not — `not` inverts the fire condition
            return new GuardrailDecision.Block("guardrail_violation",
                    "prompt " + (not ? "failed" : "matched") + " the contains check (operator=" + operator + ")");
        }
        return GuardrailDecision.ALLOW;
    }

    private String liveString(String key, String boot) {
        return settings() == null ? boot : settings().stringParam(name(), key, boot);
    }

    private boolean liveBool(String key, boolean boot) {
        return settings() == null ? boot : settings().boolParam(name(), key, boot);
    }
}
