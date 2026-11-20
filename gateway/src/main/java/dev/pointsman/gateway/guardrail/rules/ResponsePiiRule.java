package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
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
import java.util.Set;

/**
 * Structured-PII redaction on the <em>response</em> — masks PII the model emitted before it reaches the
 * client. Default off + monitor.
 *
 * <p><strong>Streaming note (audit A-G3):</strong> when this rule is enabled in {@code ENFORCE}, the
 * controller switches a {@code stream:true} request to buffer-and-replay so redaction can be applied
 * before any chunk is sent — output redaction cannot be enforced on a live stream.
 */
@Component
public class ResponsePiiRule extends AbstractGuardrail {

    private final Set<PiiPatterns.Type> types;

    /** GR-5: the shared engine seam (see {@link PiiRule} — the Ruling R lineage note applies to the
     *  OUTPUT side identically; a down engine on this stage withholds a billed response under
     *  effective-ENFORCE, the GR-1 wrinkle already ruled). */
    private final dev.pointsman.gateway.guardrail.detect.PiiEngine engine;

    /** Pre-GR-5 shape (existing fixtures): the byte-identical regex engine. */
    public ResponsePiiRule(ResponsePiiProperties props) {
        this(props, new dev.pointsman.gateway.guardrail.detect.RegexEngine());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ResponsePiiRule(ResponsePiiProperties props, dev.pointsman.gateway.guardrail.detect.PiiEngine engine) {
        super(props.enabled(), GuardrailMode.parse(props.mode()));
        this.engine = engine;
        EnumSet<PiiPatterns.Type> set = EnumSet.noneOf(PiiPatterns.Type.class);
        for (String t : props.types()) {
            PiiPatterns.parseType(t).ifPresent(set::add);
        }
        this.types = set.isEmpty() ? PiiPatterns.DEFAULT_TYPES : set;
    }

    @Override public String name() { return "response-pii"; }

    /** UX-4: types is live and carries the GR-5 detection-set UNRULED direction trap. */
    @Override public java.util.List<dev.pointsman.gateway.guardrail.ParamDescriptor> paramDescriptors() {
        return java.util.List.of(
                // Derived from the detector enum, never restated (see PiiRule - same defect class).
                dev.pointsman.gateway.guardrail.ParamDescriptor.stringSet("types",
                        java.util.Arrays.stream(dev.pointsman.gateway.guardrail.detect.PiiPatterns.Type.values())
                                .map(Enum::name).toList(),
                        dev.pointsman.gateway.guardrail.ParamDescriptor.Clamp.UNRULED)
                        // the boot TYPE SET the read path falls back to, as lowercase names
                        .withDefault(types.stream().map(t -> t.name().toLowerCase(java.util.Locale.ROOT))
                                .sorted().toList()));
    }
    @Override public Set<Stage> stages() { return Set.of(Stage.OUTPUT); }
    @Override public int order() { return 200; }
    @Override public boolean requiresBufferedStream() { return true; } // redaction must precede any chunk

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        ChatCompletionResponse response = ctx.response();
        if (response == null || response.choices() == null) {
            return GuardrailDecision.ALLOW;
        }
        Set<PiiPatterns.Type> live = settings() == null ? types
                : settings().typesParam(name(), "types", types);
        List<ChatChoice> redacted = new ArrayList<>(response.choices().size());
        boolean changed = false;
        int entities = 0;   // GR-2: the caller-visible count (Ruling G-B)
        for (ChatChoice choice : response.choices()) {
            ChatMessage msg = choice.message();
            // Review finding 8.6, with the input rule's ruling (T-4): redaction inside a tool
            // call's JSON argument string is NOT offered - a half-redacted call may be invalid
            // JSON and what it means is unruled - so a value found in there BLOCKS and says why.
            // Before this the arguments were never read at all: an answer that was only a tool
            // call had a null content() and passed the rule unexamined.
            if (dev.pointsman.gateway.guardrail.GuardrailText.hasUnrewritableToolArguments(msg)
                    && engine.detect(dev.pointsman.gateway.guardrail.GuardrailText.toolArgumentsOf(msg), live)
                            .isPresent()) {
                return new GuardrailDecision.Block("guardrail_violation",
                        "detected PII inside a tool call's arguments in the response; this rule "
                        + "redacts message content but cannot safely rewrite a JSON argument string, "
                        + "so the response is refused rather than corrupted");
            }
            String content = msg == null ? null : msg.content();
            PiiPatterns.RedactionResult r = engine.redact(content, live);
            entities += r.count();
            if (r.changed()) {
                // G08: the tool calls stay beside the finish_reason that announces them
                redacted.add(new ChatChoice(choice.index(), msg.withContent(r.text()), choice.finishReason()));
                changed = true;
            } else {
                redacted.add(choice);
            }
        }
        if (!changed) {
            return GuardrailDecision.ALLOW;
        }
        // Step 0: withChoices, never a positional rebuild — the 6-arg rebuild here was the GR-2
        // Phase-0 finding (service_tier silently dropped on redaction); pinned reflectively in
        // MutatorFieldPreservationTest. That guarantee held at the RESPONSE level only until G08:
        // the message inside the choice was rebuilt from role and text, so a redacted answer came
        // back with finish_reason tool_calls and no tool calls. withContent keeps them (pinned in
        // MessageFieldPreservationTest).
        return GuardrailDecision.Redact.response(response.withChoices(redacted), entities);
    }
}
