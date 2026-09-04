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

    /** The shipped ReDoS budget. */
    public BlockedPatternRule(BlockedPatternProperties props) {
        this(props, RegexScan.DEFAULT_BUDGET);
    }

    /** {@code pointsman.guardrails.regex-budget-chars}: char accesses one pattern may spend on one
     *  message before it is declared a probable ReDoS and skipped for that message (fail-open for
     *  that pattern, logged at WARN, NOT counted - see findings). Shared with the response rule. */
    @org.springframework.beans.factory.annotation.Autowired
    public BlockedPatternRule(BlockedPatternProperties props,
                              @org.springframework.beans.factory.annotation.Value("${pointsman.guardrails.regex-budget-chars:5000000}") long regexBudgetChars) {
        super(props.enabled(), GuardrailMode.parse(props.mode()));
        this.patterns = RegexScan.compile(props.patterns(), "blocked-pattern");
        this.regexBudgetChars = RegexScan.checkedBudget(regexBudgetChars);
    }

    private final long regexBudgetChars;

    public long regexBudgetChars() {
        return regexBudgetChars;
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
            int hit = RegexScan.firstMatch(patterns, GuardrailText.scannable(m), regexBudgetChars,
                    i -> countDegraded("regex_aborted", "pattern", String.valueOf(i)));
            if (hit >= 0) {
                return new GuardrailDecision.Block("guardrail_violation",
                        "prompt matched a blocked pattern (#" + hit + ")");
            }
        }
        return GuardrailDecision.ALLOW;
    }
}
