package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.guardrail.ParamDescriptor;
import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.guardrail.AbstractGuardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import dev.pointsman.gateway.guardrail.detect.RegexScan;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GR-3 Pack 3 — the mutators ({@code regex-replace}, {@code add-prefix}). Both are built on
 * Step 0's copy-with helpers ({@code withMessages}) — hand-rebuilding a DTO in a mutator is a
 * review-rejection — and both are registered in {@code MutatorFieldPreservationTest}'s case list
 * (that registration IS the preservation integration). Both return COUNTED {@code Redact}s via the
 * GR-2 factories, so {@code transformed=<rule>:<n>} disclosure is automatic, not re-implemented.
 * Ruling G-C: both ship {@code enabled:false}.
 */
public final class MutatorRules {

    private MutatorRules() { }

    // ── regex-replace ─────────────────────────────────────────────────────────

    /** {@code pointsman.guardrails.rules.regex-replace}. */
    @ConfigurationProperties("pointsman.guardrails.rules.regex-replace")
    public record RegexReplaceProperties(Boolean enabled, String mode, String pattern, String replacement) {
        public RegexReplaceProperties {
            if (enabled == null) enabled = false;
            if (mode == null || mode.isBlank()) mode = "enforce";
            if (pattern == null) pattern = "";
            if (replacement == null) replacement = "";
        }
    }

    /**
     * Replaces every match of the operator-configured pattern across the full message list;
     * {@code count} = total replacements made (the GR-2 disclosure number). The pattern is compiled
     * once at boot through {@link RegexScan} (ReDoS-guarded, bad pattern logged and no-op'd — the
     * BlockedPatternRule idiom).
     */
    @Component
    public static class RegexReplaceRule extends AbstractGuardrail {
        private final Pattern pattern;   // null = unconfigured/bad → no-op
        private final String replacement;

        public RegexReplaceRule(RegexReplaceProperties p) {
            super(p.enabled(), GuardrailMode.parse(p.mode()));
            List<Pattern> compiled = RegexScan.compile(
                    p.pattern().isBlank() ? List.of() : List.of(p.pattern()), "regex-replace");
            this.pattern = compiled.isEmpty() ? null : compiled.get(0);
            this.replacement = p.replacement();
        }

        @Override public String name() { return "regex-replace"; }

        /** UX-4: BOTH BOOT (pattern compiled + replacement captured in the ctor; the store would
         *  accept writes the rule never reads - the audit's lying-controls-in-waiting, now refused
         *  at the write path and shown read-only by the editor). */
        @Override public java.util.List<ParamDescriptor> paramDescriptors() {
            return java.util.List.of(ParamDescriptor.boot("pattern", ParamDescriptor.Shape.STRING)
                            .withDefault(pattern == null ? "" : pattern.pattern()),
                    ParamDescriptor.boot("replacement", ParamDescriptor.Shape.STRING)
                            .withDefault(replacement));
        }
        @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
        @Override public int order() { return 180; }   // after the pure checks, before PII (300s)

        @Override
        public GuardrailDecision inspect(GuardrailContext ctx) {
            if (pattern == null) {
                return GuardrailDecision.ALLOW;
            }
            List<ChatMessage> out = new ArrayList<>(ctx.request().messages().size());
            int replaced = 0;
            boolean changed = false;
            for (ChatMessage m : ctx.request().messages()) {
                if (m.content() == null) {
                    out.add(m);
                    continue;
                }
                Matcher matcher = pattern.matcher(m.content());
                int hits = 0;
                while (matcher.find()) {
                    hits++;
                }
                if (hits == 0) {
                    out.add(m);
                    continue;
                }
                out.add(m.withContent(pattern.matcher(m.content())
                        .replaceAll(Matcher.quoteReplacement(replacement))));   // G08
                replaced += hits;
                changed = true;
            }
            if (!changed) {
                return GuardrailDecision.ALLOW;
            }
            // Step 0: withMessages — every untouched component survives by construction.
            return GuardrailDecision.Redact.request(ctx.request().withMessages(out), replaced);
        }
    }

    // ── add-prefix ────────────────────────────────────────────────────────────

    /** {@code pointsman.guardrails.rules.add-prefix}; {@code target}: {@code system} (prepend a system
     *  message) or {@code user} (prefix the first user message's content). */
    @ConfigurationProperties("pointsman.guardrails.rules.add-prefix")
    public record AddPrefixProperties(Boolean enabled, String mode, String content, String target) {
        public AddPrefixProperties {
            if (enabled == null) enabled = false;
            if (mode == null || mode.isBlank()) mode = "enforce";
            if (content == null) content = "";
            if (target == null || target.isBlank()) target = "system";
        }
    }

    /**
     * Prepends operator-configured content — as a NEW leading system message ({@code target:system},
     * the default) or as a prefix on the FIRST user message ({@code target:user}). Idempotent per
     * request by construction (runs once per chain walk); {@code count} = 1 (one injection — the
     * GR-2 disclosure number).
     */
    @Component
    public static class AddPrefixRule extends AbstractGuardrail {
        private final String bootContent;
        private final String bootTarget;

        public AddPrefixRule(AddPrefixProperties p) {
            super(p.enabled(), GuardrailMode.parse(p.mode()));
            this.bootContent = p.content();
            this.bootTarget = p.target();
        }

        @Override public String name() { return "add-prefix"; }

        /** UX-4: both live; target is a closed enum. */
        @Override public java.util.List<ParamDescriptor> paramDescriptors() {
            return java.util.List.of(ParamDescriptor.string("content").withDefault(bootContent),
                    ParamDescriptor.enumOf("target", java.util.List.of("system", "user"))
                            .withDefault(bootTarget));
        }
        @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
        @Override public int order() { return 110; }   // injects context — before every check reads the text

        @Override
        public GuardrailDecision inspect(GuardrailContext ctx) {
            String content = settings() == null ? bootContent
                    : settings().stringParam(name(), "content", bootContent);
            if (content.isBlank()) {
                return GuardrailDecision.ALLOW;
            }
            String target = settings() == null ? bootTarget
                    : settings().stringParam(name(), "target", bootTarget);

            List<ChatMessage> msgs = ctx.request().messages();
            List<ChatMessage> out = new ArrayList<>(msgs.size() + 1);
            if ("user".equalsIgnoreCase(target)) {
                boolean applied = false;
                for (ChatMessage m : msgs) {
                    if (!applied && "user".equals(m.role())) {
                        out.add(m.withContent(content + (m.content() == null ? "" : m.content())));   // G08: a text-plus-image first turn keeps its image
                        applied = true;
                    } else {
                        out.add(m);
                    }
                }
                if (!applied) {
                    return GuardrailDecision.ALLOW;   // no user message → nothing to prefix
                }
            } else {
                out.add(new ChatMessage("system", content));
                out.addAll(msgs);
            }
            return GuardrailDecision.Redact.request(ctx.request().withMessages(out), 1);
        }
    }
}
