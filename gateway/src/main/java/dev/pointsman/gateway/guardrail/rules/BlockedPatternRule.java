package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.guardrail.ParamDescriptor;
import dev.pointsman.gateway.guardrail.GuardrailText;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.guardrail.AbstractGuardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import dev.pointsman.gateway.guardrail.detect.RegexScan;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Blocks requests whose prompt matches an operator-supplied regex (banned phrases, competitor names,
 * crude prompt-injection markers, denied-topic keywords - one mechanism). Patterns are compiled once at
 * startup (bad ones logged and skipped) and matched ReDoS-guarded via {@link RegexScan}, so a
 * catastrophically-backtracking pattern aborts and fails open rather than hanging the request (audit
 * A-G6). No-op when no patterns are configured.
 */
@Component
public class BlockedPatternRule extends AbstractGuardrail {

    private final List<Pattern> patterns;

    public BlockedPatternRule(BlockedPatternProperties props) {
        super(props.enabled(), GuardrailMode.parse(props.mode()));
        this.patterns = RegexScan.compile(props.patterns(), "blocked-pattern");
    }

    @Override public String name() { return "blocked-pattern"; }

    /** UX-4: patterns are BOOT (ctor-compiled) - the write path refuses them; the editor shows read-only. */
    @Override public java.util.List<ParamDescriptor> paramDescriptors() {
        return java.util.List.of(ParamDescriptor.boot("patterns", ParamDescriptor.Shape.STRING_SET)
                // the COMPILED set - what the rule actually matches, not what the config hoped
                .withDefault(patterns.stream().map(java.util.regex.Pattern::pattern).toList()));
    }
    @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
    @Override public int order() { return 200; }

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        if (patterns.isEmpty()) {
            return GuardrailDecision.ALLOW;
        }
        for (ChatMessage m : ctx.request().messages()) {
            int hit = RegexScan.firstMatch(patterns, GuardrailText.scannable(m), RegexScan.DEFAULT_BUDGET);
            if (hit >= 0) {
                return new GuardrailDecision.Block("guardrail_violation",
                        "prompt matched a blocked pattern (#" + hit + ")");
            }
        }
        return GuardrailDecision.ALLOW;
    }
}
