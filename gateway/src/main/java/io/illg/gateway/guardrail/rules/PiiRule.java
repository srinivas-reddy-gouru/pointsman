package io.illg.gateway.guardrail.rules;

import io.illg.gateway.api.dto.ChatCompletionRequest;
import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.guardrail.AbstractGuardrail;
import io.illg.gateway.guardrail.GuardrailContext;
import io.illg.gateway.guardrail.GuardrailDecision;
import io.illg.gateway.guardrail.GuardrailMode;
import io.illg.gateway.guardrail.Stage;
import io.illg.gateway.guardrail.detect.PiiPatterns;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Structured-PII guardrail on the prompt: <strong>redact</strong> (default — mask matches and continue)
 * or <strong>block</strong>. Redaction rewrites only the message contents and <em>preserves every other
 * request field</em> (model, max_tokens, temperature, stream) — the field-corruption lesson from
 * LiteLLM #24913 (audit A-G4). Default off + monitor (regex PII has false positives).
 */
@Component
public class PiiRule extends AbstractGuardrail {

    private final boolean redactAction;
    private final Set<PiiPatterns.Type> types;

    public PiiRule(PiiProperties props) {
        super(props.enabled(), GuardrailMode.parse(props.mode()));
        this.redactAction = !"block".equalsIgnoreCase(props.action());
        this.types = resolveTypes(props.types());
    }

    private static Set<PiiPatterns.Type> resolveTypes(List<String> raw) {
        EnumSet<PiiPatterns.Type> set = EnumSet.noneOf(PiiPatterns.Type.class);
        for (String t : raw) {
            PiiPatterns.parseType(t).ifPresent(set::add);
        }
        return set.isEmpty() ? PiiPatterns.DEFAULT_TYPES : set;
    }

    @Override public String name() { return "pii"; }
    @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
    @Override public int order() { return 250; }

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        ChatCompletionRequest request = ctx.request();
        if (!redactAction) {
            for (ChatMessage m : request.messages()) {
                var hit = PiiPatterns.detect(m.content(), types);
                if (hit.isPresent()) {
                    return new GuardrailDecision.Block("guardrail_violation",
                            "detected PII in the prompt (" + hit.get().name().toLowerCase(Locale.ROOT) + ")");
                }
            }
            return GuardrailDecision.ALLOW;
        }

        // redact: rewrite message contents, keep everything else identical
        List<ChatMessage> redacted = new ArrayList<>(request.messages().size());
        boolean changed = false;
        for (ChatMessage m : request.messages()) {
            PiiPatterns.RedactionResult r = PiiPatterns.redact(m.content(), types);
            redacted.add(r.changed() ? new ChatMessage(m.role(), r.text()) : m);
            changed |= r.changed();
        }
        if (!changed) {
            return GuardrailDecision.ALLOW;
        }
        return GuardrailDecision.Redact.request(new ChatCompletionRequest(
                request.model(), redacted, request.maxTokens(), request.temperature(), request.stream()));
    }
}
