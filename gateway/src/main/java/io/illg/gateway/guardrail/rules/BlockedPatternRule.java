package io.illg.gateway.guardrail.rules;

import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.guardrail.AbstractGuardrail;
import io.illg.gateway.guardrail.GuardrailContext;
import io.illg.gateway.guardrail.GuardrailDecision;
import io.illg.gateway.guardrail.GuardrailMode;
import io.illg.gateway.guardrail.Stage;
import io.illg.gateway.guardrail.detect.BoundedCharSequence;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Blocks requests whose prompt matches an operator-supplied regex (banned phrases, competitor names,
 * crude prompt-injection markers, denied-topic keywords — one mechanism). Patterns are compiled once at
 * startup (bad ones are logged and skipped) and matched against a {@link BoundedCharSequence} so a
 * catastrophically-backtracking pattern aborts and fails open rather than hanging the request (audit
 * A-G6). No-op when no patterns are configured.
 */
@Component
public class BlockedPatternRule extends AbstractGuardrail {

    private static final Logger log = LoggerFactory.getLogger(BlockedPatternRule.class);
    /** Max char accesses per match before declaring probable ReDoS — generous, but bounds runaway backtracking. */
    private static final long REDOS_BUDGET = 5_000_000L;

    private final List<Pattern> patterns;

    public BlockedPatternRule(BlockedPatternProperties props) {
        super(props.enabled(), GuardrailMode.parse(props.mode()));
        this.patterns = compile(props.patterns());
    }

    private static List<Pattern> compile(List<String> raw) {
        List<Pattern> compiled = new ArrayList<>();
        for (String r : raw) {
            try {
                compiled.add(Pattern.compile(r));
            } catch (PatternSyntaxException e) {
                log.warn("blocked-pattern: skipping invalid regex {}: {}", r, e.getMessage());
            }
        }
        return List.copyOf(compiled);
    }

    @Override public String name() { return "blocked-pattern"; }
    @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
    @Override public int order() { return 200; }

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        if (patterns.isEmpty()) {
            return GuardrailDecision.ALLOW;
        }
        for (ChatMessage m : ctx.request().messages()) {
            if (m.content() == null || m.content().isEmpty()) {
                continue;
            }
            BoundedCharSequence seq = new BoundedCharSequence(m.content(), REDOS_BUDGET);
            for (int i = 0; i < patterns.size(); i++) {
                try {
                    if (patterns.get(i).matcher(seq).find()) {
                        return new GuardrailDecision.Block("guardrail_violation",
                                "prompt matched a blocked pattern (#" + i + ")");
                    }
                } catch (BoundedCharSequence.ReDoSAbortedException e) {
                    // A pathological pattern aborted; skip it (fail open for this one) and keep checking.
                    log.warn("blocked-pattern: pattern #{} aborted (possible ReDoS), skipping", i);
                }
            }
        }
        return GuardrailDecision.ALLOW;
    }
}
