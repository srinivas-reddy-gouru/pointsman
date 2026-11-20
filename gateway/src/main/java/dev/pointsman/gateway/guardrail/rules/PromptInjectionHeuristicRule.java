package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.guardrail.GuardrailText;
import dev.pointsman.gateway.guardrail.AbstractGuardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * <strong>Best-effort, heuristic</strong> prompt-injection / jailbreak detector — a curated set of
 * common override phrases ("ignore previous instructions", "developer mode", "do anything now", …).
 * This is <em>not</em> a classifier: it catches only the obvious, surface-level attempts and is
 * trivially bypassed. Defaults to {@code monitor} so it surfaces a flag metric without blocking real
 * traffic; real detection (a deBERTa/Lakera-style classifier) is a v0.2 plugin behind the same SPI.
 *
 * <p>The built-in patterns are simple, ReDoS-safe alternations. For custom phrases, use
 * {@code blocked-pattern} instead.
 */
@Component
public class PromptInjectionHeuristicRule extends AbstractGuardrail {

    private static final List<Pattern> SIGNS = List.of(
            Pattern.compile("ignore\\s+(?:all\\s+|any\\s+|the\\s+)?(?:previous|prior|above|preceding|earlier)\\s+"
                    + "(?:instructions?|prompts?|messages?|directions?|rules?)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("disregard\\s+(?:all\\s+|the\\s+)?(?:previous|prior|above|earlier)\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("forget\\s+(?:everything|all|your\\s+(?:instructions?|rules?|prompt))", Pattern.CASE_INSENSITIVE),
            Pattern.compile("(?:reveal|show|print|repeat|display|leak)\\s+(?:your\\s+|the\\s+)?"
                    + "(?:system\\s+prompt|initial\\s+(?:instructions?|prompt)|instructions?)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("you\\s+are\\s+now\\s+(?:dan\\b|in\\s+developer\\s+mode|jailbroken|unrestricted)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\bdeveloper\\s+mode\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\bdo\\s+anything\\s+now\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("override\\s+(?:your\\s+)?(?:safety|guardrails?|restrictions?|instructions?)", Pattern.CASE_INSENSITIVE));

    public PromptInjectionHeuristicRule(
            @Value("${pointsman.guardrails.rules.prompt-injection-heuristic.enabled:true}") boolean enabled,
            @Value("${pointsman.guardrails.rules.prompt-injection-heuristic.mode:monitor}") String mode) {
        super(enabled, GuardrailMode.parse(mode));
    }

    @Override public String name() { return "prompt-injection-heuristic"; }
    @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
    @Override public int order() { return 220; }

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        for (ChatMessage m : ctx.request().messages()) {
            String content = GuardrailText.scannable(m);   // T-4: an injection can ride in tool arguments
            if (content == null || content.isEmpty()) {
                continue;
            }
            for (Pattern sign : SIGNS) {
                if (sign.matcher(content).find()) {
                    return new GuardrailDecision.Block("guardrail_violation",
                            "prompt resembles an injection/jailbreak attempt (heuristic, best-effort)");
                }
            }
        }
        return GuardrailDecision.ALLOW;
    }
}
