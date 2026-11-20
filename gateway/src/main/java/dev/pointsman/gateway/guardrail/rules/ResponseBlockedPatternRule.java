package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.guardrail.ParamDescriptor;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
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
 * Blocks responses whose answer matches an operator-supplied regex (banned content, leaked markers,
 * refusal strings you don't want served, …). Operator patterns are compiled at startup and matched
 * ReDoS-guarded via {@link RegexScan}. No-op when no patterns are configured.
 *
 * <p>Because a block can't un-send a started stream, this rule {@link #requiresBufferedStream() forces}
 * a streaming request to buffer-and-replay <em>only when it actually has patterns to enforce</em>
 * (audit A-G3) — an empty configuration leaves live streaming untouched.
 */
@Component
public class ResponseBlockedPatternRule extends AbstractGuardrail {

    private final List<Pattern> patterns;

    /** The shipped ReDoS budget. */
    public ResponseBlockedPatternRule(ResponseBlockedPatternProperties props) {
        this(props, RegexScan.DEFAULT_BUDGET);
    }

    /** The same {@code pointsman.guardrails.regex-budget-chars} the input rule reads. */
    @org.springframework.beans.factory.annotation.Autowired
    public ResponseBlockedPatternRule(ResponseBlockedPatternProperties props,
                                      @org.springframework.beans.factory.annotation.Value("${pointsman.guardrails.regex-budget-chars:5000000}") long regexBudgetChars) {
        super(props.enabled(), GuardrailMode.parse(props.mode()));
        this.patterns = RegexScan.compile(props.patterns(), "response-blocked-pattern");
        this.regexBudgetChars = RegexScan.checkedBudget(regexBudgetChars);
    }

    private final long regexBudgetChars;

    public long regexBudgetChars() {
        return regexBudgetChars;
    }

    @Override public String name() { return "response-blocked-pattern"; }

    /** UX-4: patterns are BOOT (ctor-compiled) - the write path refuses them; the editor shows read-only. */
    @Override public java.util.List<ParamDescriptor> paramDescriptors() {
        return java.util.List.of(ParamDescriptor.boot("patterns", ParamDescriptor.Shape.STRING_SET)
                // the COMPILED set - what the rule actually matches, not what the config hoped
                .withDefault(patterns.stream().map(java.util.regex.Pattern::pattern).toList()));
    }
    @Override public Set<Stage> stages() { return Set.of(Stage.OUTPUT); }
    @Override public int order() { return 150; }

    /** Only force stream buffering when there are patterns to enforce (else it'd needlessly defeat streaming). */
    @Override public boolean requiresBufferedStream() { return !patterns.isEmpty(); }

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        ChatCompletionResponse response = ctx.response();
        if (patterns.isEmpty() || response == null || response.choices() == null) {
            return GuardrailDecision.ALLOW;
        }
        for (ChatChoice choice : response.choices()) {
            // Review finding 8.6: content plus tool-call arguments (a tool-call-only answer has
            // a null content and its text lives in function.arguments).
            String content = dev.pointsman.gateway.guardrail.GuardrailText.scannable(choice.message());
            int hit = RegexScan.firstMatch(patterns, content, regexBudgetChars,
                    i -> countDegraded("regex_aborted", "pattern", String.valueOf(i)));
            if (hit >= 0) {
                return new GuardrailDecision.Block("guardrail_violation",
                        "response matched a blocked pattern (#" + hit + ")");
            }
        }
        return GuardrailDecision.ALLOW;
    }
}
