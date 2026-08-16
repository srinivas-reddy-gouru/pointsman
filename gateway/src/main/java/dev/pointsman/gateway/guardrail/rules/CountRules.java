package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.guardrail.GuardrailMode;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * GR-3 Pack 1 — the three count checks as {@link TextCountRule} subclasses, with their
 * per-rule config records. Grouped in one file deliberately: the measure is the ONLY difference,
 * and the shared base carries the range semantics.
 */
public final class CountRules {

    private CountRules() { }

    /** {@code pointsman.guardrails.rules.char-count} (G-C: enabled:false). */
    @ConfigurationProperties("pointsman.guardrails.rules.char-count")
    public record CharCountProperties(Boolean enabled, String mode, Integer min, Integer max) {
        public CharCountProperties {
            if (enabled == null) enabled = false;
            if (mode == null || mode.isBlank()) mode = "enforce";
            if (min == null) min = 0;
            if (max == null) max = 0;
        }
    }

    @Component
    public static class CharCountRule extends TextCountRule {
        public CharCountRule(CharCountProperties p) {
            super(p.enabled(), GuardrailMode.parse(p.mode()), p.min(), p.max());
        }
        @Override public String name() { return "char-count"; }
        @Override long measure(String text) { return text.length(); }
    }

    /** {@code pointsman.guardrails.rules.word-count} (G-C: enabled:false). */
    @ConfigurationProperties("pointsman.guardrails.rules.word-count")
    public record WordCountProperties(Boolean enabled, String mode, Integer min, Integer max) {
        public WordCountProperties {
            if (enabled == null) enabled = false;
            if (mode == null || mode.isBlank()) mode = "enforce";
            if (min == null) min = 0;
            if (max == null) max = 0;
        }
    }

    @Component
    public static class WordCountRule extends TextCountRule {
        public WordCountRule(WordCountProperties p) {
            super(p.enabled(), GuardrailMode.parse(p.mode()), p.min(), p.max());
        }
        @Override public String name() { return "word-count"; }
        @Override long measure(String text) {
            String t = text.strip();
            return t.isEmpty() ? 0 : t.split("\\s+").length;
        }
    }

    /** {@code pointsman.guardrails.rules.sentence-count} (G-C: enabled:false). */
    @ConfigurationProperties("pointsman.guardrails.rules.sentence-count")
    public record SentenceCountProperties(Boolean enabled, String mode, Integer min, Integer max) {
        public SentenceCountProperties {
            if (enabled == null) enabled = false;
            if (mode == null || mode.isBlank()) mode = "enforce";
            if (min == null) min = 0;
            if (max == null) max = 0;
        }
    }

    @Component
    public static class SentenceCountRule extends TextCountRule {
        public SentenceCountRule(SentenceCountProperties p) {
            super(p.enabled(), GuardrailMode.parse(p.mode()), p.min(), p.max());
        }
        @Override public String name() { return "sentence-count"; }
        @Override long measure(String text) {
            String t = text.strip();
            if (t.isEmpty()) {
                return 0;
            }
            // terminator runs split sentences; a text without a terminator is one sentence
            return t.split("[.!?]+\\s*").length;
        }
    }
}
