package dev.pointsman.gateway.api.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.api.dto.ChatCompletionRequest;
import dev.pointsman.gateway.api.dto.ChatCompletionResponse;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.guardrail.ExternalGuardrail;
import dev.pointsman.gateway.guardrail.Guardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import dev.pointsman.gateway.guardrail.detect.PiiEngine;
import dev.pointsman.gateway.guardrail.detect.PresidioEngine;
import dev.pointsman.gateway.guardrail.settings.GuardrailResolver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * UX-3 — the dry-run walk: a pasted prompt through the chain, per-rule verdicts, NO side effects.
 *
 * <h2>The three guarantees (the trace's fine print, made structural)</h2>
 * <ul>
 *   <li><b>Leaves no trace.</b> This service holds NO sink — no auditor, no meter registry, no
 *       tracing, and it never touches {@code GuardrailService}. In-process rules' {@code inspect}
 *       is pure; the one rule family with an internal metric (externals' latency timer) is never
 *       invoked (below). A dry-run writes zero {@code guardrail_events} rows and moves zero
 *       production counters — pinned against the real Spring context.</li>
 *   <li><b>Externals not evaluated.</b> An external check ({@link ExternalGuardrail}, or the PII
 *       rules when the Presidio engine is active) would send the operator's test prompt to a real
 *       vendor with real credentials at real cost — so its row is the verdict state
 *       {@code "external — not evaluated"}, per the ruling. It is never invoked.</li>
 *   <li><b>Every verdict is a "would".</b> The response vocabulary itself carries the phrasing —
 *       {@code would pass / would block / would redact: N / would flag / would fail open|closed}
 *       — plus the three non-verdicts {@code not reached}, {@code external — not evaluated},
 *       {@code no response provided}.</li>
 * </ul>
 *
 * <h2>The composed walk (as ruled)</h2>
 * ALL rules walk in the chain's own (stage, order) — including disabled ones, which
 * shadow-evaluate at their position against the FLOWING payload without transforming. An
 * effective-ENFORCE transform (Redact) applies and flows forward — downstream rows'
 * {@code saw} column says {@code transformed}, and the transformed text after each mutator rides
 * the response. An effective-ENFORCE Block HALTS the stage: every downstream station in that
 * stage returns {@code not reached}. Monitor rules shadow-evaluate (a Block reads
 * {@code would flag}); a disabled rule's shadow keeps the decision's own nature (a Block reads
 * {@code would block} at state {@code off} — the state column is the disambiguator). Both-stage
 * rules produce one row per stage, always. Global-effective context in v1 (the org-preview
 * selector is designed-in FE-side, wired later).
 */
@Service
public class GuardrailDryRunService {

    private final List<Guardrail> guardrails;
    private final GuardrailResolver resolver;
    private final ObjectProvider<PiiEngine> piiEngine;

    public GuardrailDryRunService(List<Guardrail> guardrails,
                                  GuardrailResolver resolver,
                                  ObjectProvider<PiiEngine> piiEngine) {
        this.guardrails = guardrails;
        this.resolver = resolver;
        this.piiEngine = piiEngine;
    }

    public DryRunResponse run(List<ChatMessage> messages, String responseText) {
        List<TraceRow> rows = new ArrayList<>();
        List<TransformStep> transforms = new ArrayList<>();

        ChatCompletionRequest request = new ChatCompletionRequest(
                "dry-run", messages, null, null, false);
        Walked input = walkInput(request, rows, transforms);

        if (input.halted()) {
            // an input block means the model is never called — the output stage doesn't run at
            // all, and the trace says so rather than pretending a response existed
            for (Guardrail g : sorted(Stage.OUTPUT)) {
                rows.add(new TraceRow(g.name(), "output", g.order(), stateOf(g), null, "not reached"));
            }
        } else if (responseText != null && !responseText.isBlank()) {
            ChatCompletionResponse response = new ChatCompletionResponse("dry-run", "chat.completion",
                    0L, "dry-run",
                    List.of(new ChatChoice(0, new ChatMessage("assistant", responseText), "stop")),
                    new Usage(0, 0, 0));
            walkOutput(response, input.request(), rows, transforms);
        } else {
            // both-stage rules produce one row per stage, ALWAYS — without a synthetic response
            // the output stations exist but say so honestly
            for (Guardrail g : sorted(Stage.OUTPUT)) {
                rows.add(new TraceRow(g.name(), "output", g.order(), stateOf(g), null,
                        "no response provided"));
            }
        }
        return new DryRunResponse(rows, transforms);
    }

    private record Walked(ChatCompletionRequest request, boolean halted) { }

    private Walked walkInput(ChatCompletionRequest request,
                             List<TraceRow> rows, List<TransformStep> transforms) {
        ChatCompletionRequest current = request;
        boolean transformed = false;
        boolean halted = false;
        for (Guardrail g : sorted(Stage.INPUT)) {
            String state = stateOf(g);
            if (halted) {
                rows.add(new TraceRow(g.name(), "input", g.order(), state, null, "not reached"));
                continue;
            }
            if (isExternal(g)) {
                rows.add(new TraceRow(g.name(), "input", g.order(), state, null, "external - not evaluated"));
                continue;
            }
            String saw = transformed ? "transformed" : "original";
            GuardrailContext ctx = new GuardrailContext(Stage.INPUT, current, null, "_dry_run");
            Step step = evaluate(g, ctx, state);
            rows.add(new TraceRow(g.name(), "input", g.order(), state, saw, step.verdict));
            if (step.halts) {
                halted = true;
            }
            if (step.transformedRequest != null) {
                String beforeText = joinedText(current.messages());
                current = step.transformedRequest;
                transformed = true;
                String afterText = joinedText(current.messages());
                transforms.add(new TransformStep(g.name(), "input", afterText,
                        TransformDiff.changedRegions(beforeText, afterText)));
            }
        }
        return new Walked(current, halted);
    }

    private void walkOutput(ChatCompletionResponse response, ChatCompletionRequest request,
                            List<TraceRow> rows, List<TransformStep> transforms) {
        ChatCompletionResponse current = response;
        boolean transformed = false;
        boolean halted = false;
        for (Guardrail g : sorted(Stage.OUTPUT)) {
            String state = stateOf(g);
            if (halted) {
                rows.add(new TraceRow(g.name(), "output", g.order(), state, null, "not reached"));
                continue;
            }
            if (isExternal(g)) {
                rows.add(new TraceRow(g.name(), "output", g.order(), state, null, "external - not evaluated"));
                continue;
            }
            String saw = transformed ? "transformed" : "original";
            GuardrailContext ctx = new GuardrailContext(Stage.OUTPUT, request, current, "_dry_run");
            Step step = evaluate(g, ctx, state);
            rows.add(new TraceRow(g.name(), "output", g.order(), state, saw, step.verdict));
            if (step.halts) {
                halted = true;
            }
            if (step.transformedResponse != null) {
                String beforeText = choicesText(current);
                current = step.transformedResponse;
                transformed = true;
                String afterText = choicesText(current);
                transforms.add(new TransformStep(g.name(), "output", afterText,
                        TransformDiff.changedRegions(beforeText, afterText)));
            }
        }
    }

    private record Step(String verdict, boolean halts,
                        ChatCompletionRequest transformedRequest,
                        ChatCompletionResponse transformedResponse) {
        static Step of(String verdict) { return new Step(verdict, false, null, null); }
    }

    /** One station's shadow-or-composed evaluation — sink-free by construction. */
    private Step evaluate(Guardrail g, GuardrailContext ctx, String state) {
        boolean enforcing = "enforce".equals(state);
        GuardrailDecision d;
        try {
            d = g.inspect(ctx);
        } catch (RuntimeException e) {
            // GR-1's fail-behavior, spoken in the would-tense — nothing is counted or written
            boolean failClosed = enforcing && !resolver.failOpenOnError(g.name());
            return Step.of(failClosed ? "would fail closed" : "would fail open");
        }
        if (d == null || d instanceof GuardrailDecision.Allow) {
            return Step.of("would pass");
        }
        if (d instanceof GuardrailDecision.Block) {
            if (enforcing) {
                return new Step("would block", true, null, null);   // halts the stage
            }
            // monitor shadows as a flag; a disabled rule's shadow keeps the decision's nature —
            // the state column (off) is the disambiguator
            return Step.of("monitor".equals(state) ? "would flag" : "would block");
        }
        GuardrailDecision.Redact r = (GuardrailDecision.Redact) d;
        String verdict = r.count() >= 0 ? "would redact: " + r.count() : "would redact";
        if (enforcing) {
            return new Step(verdict, false, r.request(), r.response());   // the transform flows
        }
        return Step.of(verdict);   // shadow: reported, never applied
    }

    /** External = the check would leave the process: the GR-4/GR-6 family, or the PII rules
     *  when Presidio is the active engine (the health page's own definition). */
    private boolean isExternal(Guardrail g) {
        if (g instanceof ExternalGuardrail) {
            return true;
        }
        return piiEngine.getIfAvailable() instanceof PresidioEngine
                && ("pii".equals(g.name()) || "response-pii".equals(g.name()));
    }

    private String stateOf(Guardrail g) {
        if (!resolver.effectiveEnabled(g, g.enabled(), null)) {
            return "off";
        }
        return resolver.effectiveMode(g, g.mode(), null) == GuardrailMode.ENFORCE ? "enforce" : "monitor";
    }

    private List<Guardrail> sorted(Stage stage) {
        return guardrails.stream()
                .filter(g -> g.stages().contains(stage))
                .sorted(Comparator.comparingInt(Guardrail::order))
                .toList();
    }

    private static String joinedText(List<ChatMessage> messages) {
        StringBuilder sb = new StringBuilder();
        for (ChatMessage m : messages) {
            if (m.content() != null) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(m.content());
            }
        }
        return sb.toString();
    }

    private static String choicesText(ChatCompletionResponse response) {
        StringBuilder sb = new StringBuilder();
        for (ChatChoice c : response.choices()) {
            if (c.message() != null && c.message().content() != null) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(c.message().content());
            }
        }
        return sb.toString();
    }

    // ── wire shape ───────────────────────────────────────────────────────────────────

    public record DryRunResponse(List<TraceRow> rows, List<TransformStep> transforms) { }

    public record TraceRow(
            String name,
            String stage,
            int order,
            @JsonProperty("effective_state") String effectiveState,
            String saw,          // original | transformed | null (station didn't evaluate)
            String verdict) { }

    /**
     * The flowing text after a mutator applied — the operator's own input, echoed, never stored.
     * {@code spans} (Phase 3 seam) are the changed regions of {@code text}, derived by diffing
     * against the text the mutator received ({@link TransformDiff}): "this region changed", never
     * "this is what the rule matched". {@code null} when the diff exceeded its budget — the panel
     * renders plain text rather than an approximate highlight.
     */
    public record TransformStep(String after, String stage, String text,
                                List<TransformDiff.Span> spans) { }
}
