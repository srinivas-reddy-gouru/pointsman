package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.guardrail.GuardrailText;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.guardrail.AbstractGuardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import dev.pointsman.gateway.guardrail.detect.PiiPatterns;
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

    /** boot fallbacks (P5b): the DB snapshot overrides both when a row exists. */
    private final String bootAction;
    private final Set<PiiPatterns.Type> types;
    /** GR-5: the engine seam — Ruling R's founding hypothetical made literal. "A failing PII
     *  redactor currently lets traffic through" was G-2's motivating case; with an engine that can
     *  genuinely be down (Presidio), GR-1's fail-behavior is the answer: an engine throw propagates
     *  from inspect() — effective-ENFORCE fails closed, MONITOR fails open with the disclosure. */
    private final dev.pointsman.gateway.guardrail.detect.PiiEngine engine;

    /** Pre-GR-5 shape (existing fixtures): the byte-identical regex engine. */
    public PiiRule(PiiProperties props) {
        this(props, new dev.pointsman.gateway.guardrail.detect.RegexEngine());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public PiiRule(PiiProperties props, dev.pointsman.gateway.guardrail.detect.PiiEngine engine) {
        super(props.enabled(), GuardrailMode.parse(props.mode()));
        this.bootAction = props.action();
        this.types = resolveTypes(props.types());
        this.engine = engine;
    }

    private static Set<PiiPatterns.Type> resolveTypes(List<String> raw) {
        EnumSet<PiiPatterns.Type> set = EnumSet.noneOf(PiiPatterns.Type.class);
        for (String t : raw) {
            PiiPatterns.parseType(t).ifPresent(set::add);
        }
        return set.isEmpty() ? PiiPatterns.DEFAULT_TYPES : set;
    }

    @Override public String name() { return "pii"; }

    /** UX-4: THE SPLIT RULE (the build prompt's stale valid-urls example corrected against
     *  source): action/types are LIVE (types carries the GR-5 detection-set UNRULED direction
     *  trap); when the PRESIDIO engine is active this row also carries the engine's live knobs
     *  including its SECRET api-key; the engine SELECTION itself is BOOT (@Value, refuses boot
     *  without a url) and is deliberately not declared here - it is config architecture, not a
     *  rule param. */
    @Override public java.util.List<dev.pointsman.gateway.guardrail.ParamDescriptor> paramDescriptors() {
        var base = new java.util.ArrayList<>(java.util.List.of(
                dev.pointsman.gateway.guardrail.ParamDescriptor.enumOf("action",
                        java.util.List.of("redact", "block")).withDefault(bootAction),
                // Members DERIVED from the detector enum, never restated - a hand copy is the
                // frozen-map defect: a fifth Type would be honored at read and 400'd at write.
                dev.pointsman.gateway.guardrail.ParamDescriptor.stringSet("types",
                        java.util.Arrays.stream(dev.pointsman.gateway.guardrail.detect.PiiPatterns.Type.values())
                                .map(Enum::name).toList(),
                        dev.pointsman.gateway.guardrail.ParamDescriptor.Clamp.UNRULED)
                        // the boot TYPE SET the read path falls back to, as lowercase names
                        .withDefault(types.stream().map(t -> t.name().toLowerCase(java.util.Locale.ROOT))
                                .sorted().toList())));
        if (engine instanceof dev.pointsman.gateway.guardrail.detect.PresidioEngine) {
            base.add(dev.pointsman.gateway.guardrail.ParamDescriptor.boundedInt("timeout-ms", 1, 30_000));
            base.add(dev.pointsman.gateway.guardrail.ParamDescriptor.secret("api-key",
                    ((dev.pointsman.gateway.guardrail.detect.PresidioEngine) engine).hasApiKey()));
            base.add(dev.pointsman.gateway.guardrail.ParamDescriptor.string("api-key-header"));
            base.add(dev.pointsman.gateway.guardrail.ParamDescriptor.stringSet("extra-entities"));
            base.add(dev.pointsman.gateway.guardrail.ParamDescriptor.boundedInt("score-threshold-pct", 0, 100));
        }
        return java.util.List.copyOf(base);
    }
    @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
    @Override public int order() { return 250; }

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        ChatCompletionRequest request = ctx.request();
        // P5b: action + types are live DB-truth (boot values are the fallback)
        String action = settings() == null ? bootAction : settings().stringParam(name(), "action", bootAction);
        boolean redactAction = !"block".equalsIgnoreCase(action);
        Set<PiiPatterns.Type> live = settings() == null ? types
                : settings().typesParam(name(), "types", types);
        if (!redactAction) {
            for (ChatMessage m : request.messages()) {
                var hit = engine.detect(GuardrailText.scannable(m), live);   // T-4: args too
                if (hit.isPresent()) {
                    return new GuardrailDecision.Block("guardrail_violation",
                            "detected PII in the prompt (" + hit.get().name().toLowerCase(Locale.ROOT) + ")");
                }
            }
            return GuardrailDecision.ALLOW;
        }

        // redact: rewrite message contents, keep everything else identical (GR-2: counting entities
        // across the FULL message list — the disclosure needs the real number, Ruling G-B)
        List<ChatMessage> redacted = new ArrayList<>(request.messages().size());
        boolean changed = false;
        int entities = 0;
        for (ChatMessage m : request.messages()) {
            // T-4: REDACTION INSIDE TOOL ARGUMENTS IS NOT OFFERED. Rewriting a JSON argument
            // string can produce invalid JSON, and what a half-redacted tool call means is a
            // ruling nobody has made. So when the value is in there, BLOCK and say so - detection
            // without a safe mutation beats a mutation that corrupts the call.
            if (GuardrailText.hasUnrewritableToolArguments(m)
                    && engine.detect(GuardrailText.toolArgumentsOf(m), live).isPresent()) {
                return new GuardrailDecision.Block("guardrail_violation",
                        "detected PII inside a tool call's arguments; this rule redacts message "
                        + "content but cannot safely rewrite a JSON argument string, so the "
                        + "request is refused rather than corrupted");
            }
            PiiPatterns.RedactionResult r = engine.redact(m.content(), live);
            redacted.add(r.changed() ? m.withContent(r.text()) : m);   // G08: everything else kept
            changed |= r.changed();
            entities += r.count();
        }
        if (!changed) {
            return GuardrailDecision.ALLOW;
        }
        // Step 0: withMessages, never a positional rebuild — every untouched component of the
        // REQUEST survives by construction (the 5-arg rebuild here silently dropped service_tier;
        // pinned reflectively in MutatorFieldPreservationTest). The same guarantee holds one level
        // down since G08: withContent above keeps every untouched component of the MESSAGE (pinned
        // in MessageFieldPreservationTest); the two-argument rebuild it replaced dropped images,
        // tool calls, the tool call id, the name and the reasoning.
        return GuardrailDecision.Redact.request(request.withMessages(redacted), entities);
    }
}
