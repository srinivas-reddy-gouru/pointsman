package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.guardrail.ParamDescriptor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.guardrail.AbstractGuardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * GR-3 Pack 2 — the pure-text OUTPUT checks ({@code not-null}, {@code json-keys},
 * {@code contains-code}). {@code json-schema} lives in its own file (it carries the validator
 * dependency); {@code valid-urls} likewise (it does DNS I/O). All G-C: {@code enabled:false}.
 */
public final class OutputCheckRules {

    private OutputCheckRules() { }

    /** Every choice's content, null-safe. */
    private static List<String> contents(GuardrailContext ctx) {
        if (ctx.response() == null || ctx.response().choices() == null) {
            return List.of();
        }
        return ctx.response().choices().stream()
                .map(ChatChoice::message)
                .map(m -> m == null ? null : m.content())
                .toList();
    }

    // ── not-null ──────────────────────────────────────────────────────────────

    /** {@code pointsman.guardrails.rules.not-null}. */
    @ConfigurationProperties("pointsman.guardrails.rules.not-null")
    public record NotNullProperties(Boolean enabled, String mode) {
        public NotNullProperties {
            if (enabled == null) enabled = false;
            if (mode == null || mode.isBlank()) mode = "enforce";
        }
    }

    /** Fires when ANY choice's content is null/blank — an empty answer is a failed answer. */
    @Component
    public static class NotNullRule extends AbstractGuardrail {
        public NotNullRule(NotNullProperties p) {
            super(p.enabled(), GuardrailMode.parse(p.mode()));
        }
        @Override public String name() { return "not-null"; }
        @Override public Set<Stage> stages() { return Set.of(Stage.OUTPUT); }
        @Override public int order() { return 210; }

        @Override
        public GuardrailDecision inspect(GuardrailContext ctx) {
            List<String> contents = contents(ctx);
            if (contents.isEmpty()) {
                return GuardrailDecision.ALLOW;   // no choices at all is the provider adapter's problem
            }
            boolean anyEmpty = contents.stream().anyMatch(c -> c == null || c.isBlank());
            if (anyEmpty) {
                return new GuardrailDecision.Block("guardrail_violation", "response content is empty");
            }
            return GuardrailDecision.ALLOW;
        }
    }

    // ── json-keys ─────────────────────────────────────────────────────────────

    /** {@code pointsman.guardrails.rules.json-keys}. */
    @ConfigurationProperties("pointsman.guardrails.rules.json-keys")
    public record JsonKeysProperties(Boolean enabled, String mode, List<String> keys,
                                     String operator, Boolean not) {
        public JsonKeysProperties {
            if (enabled == null) enabled = false;
            if (mode == null || mode.isBlank()) mode = "enforce";
            if (keys == null) keys = List.of();
            if (operator == null || operator.isBlank()) operator = "all";
            if (not == null) not = false;
        }
    }

    /**
     * Fires when the response's JSON (fence-aware) FAILS the configured top-level-key condition —
     * {@code all} (default: every key present), {@code any}, {@code none}. Non-JSON content fails
     * the check (a caller demanding keys demands JSON first). {@code not} inverts.
     */
    @Component
    public static class JsonKeysRule extends AbstractGuardrail {
        private final ObjectMapper mapper = new ObjectMapper();
        private final Set<String> bootKeys;
        private final String bootOperator;
        private final boolean bootNot;

        public JsonKeysRule(JsonKeysProperties p) {
            super(p.enabled(), GuardrailMode.parse(p.mode()));
            Set<String> k = new LinkedHashSet<>();
            p.keys().forEach(x -> {
                if (x != null && !x.isBlank()) {
                    k.add(x.trim());
                }
            });
            this.bootKeys = Set.copyOf(k);
            this.bootOperator = p.operator();
            this.bootNot = p.not();
        }

        @Override public String name() { return "json-keys"; }

        /** UX-4: all live; operator is a closed enum. */
        @Override public java.util.List<ParamDescriptor> paramDescriptors() {
            return java.util.List.of(ParamDescriptor.stringSet("keys").withDefault(java.util.List.copyOf(bootKeys)),
                    ParamDescriptor.enumOf("operator", java.util.List.of("any", "all", "none")).withDefault(bootOperator),
                    ParamDescriptor.bool("not").withDefault(bootNot));
        }
        @Override public Set<Stage> stages() { return Set.of(Stage.OUTPUT); }
        @Override public int order() { return 230; }

        @Override
        public GuardrailDecision inspect(GuardrailContext ctx) {
            Set<String> keys = settings() == null ? bootKeys
                    : settings().stringSetParam(name(), "keys", bootKeys);
            if (keys.isEmpty()) {
                return GuardrailDecision.ALLOW;
            }
            String operator = settings() == null ? bootOperator
                    : settings().stringParam(name(), "operator", bootOperator);
            boolean not = settings() == null ? bootNot : settings().boolParam(name(), "not", bootNot);

            for (String content : contents(ctx)) {
                boolean holds = keysHold(content, keys, operator);
                if (holds == not) {   // fails the (possibly inverted) condition
                    return new GuardrailDecision.Block("guardrail_violation",
                            "response JSON " + (not ? "matched" : "failed") + " the json-keys check (operator="
                                    + operator + ")");
                }
            }
            return GuardrailDecision.ALLOW;
        }

        private boolean keysHold(String content, Set<String> keys, String operator) {
            JsonNode node;
            try {
                node = mapper.readTree(FencedContent.jsonPayload(content));
            } catch (Exception e) {
                return false;   // not JSON → the key condition cannot hold
            }
            if (node == null || !node.isObject()) {
                return false;
            }
            // stringSetParam lower-cases; compare case-insensitively so live == boot semantics
            Set<String> present = new LinkedHashSet<>();
            node.fieldNames().forEachRemaining(f -> present.add(f.toLowerCase(Locale.ROOT)));
            long hits = keys.stream().filter(k -> present.contains(k.toLowerCase(Locale.ROOT))).count();
            return switch (operator) {
                case "any" -> hits > 0;
                case "none" -> hits == 0;
                default -> hits == keys.size();   // "all"
            };
        }
    }

    // ── contains-code ─────────────────────────────────────────────────────────

    /** {@code pointsman.guardrails.rules.contains-code}. */
    @ConfigurationProperties("pointsman.guardrails.rules.contains-code")
    public record ContainsCodeProperties(Boolean enabled, String mode, String language, Boolean not) {
        public ContainsCodeProperties {
            if (enabled == null) enabled = false;
            if (mode == null || mode.isBlank()) mode = "enforce";
            if (language == null) language = "";
            if (not == null) not = false;
        }
    }

    /**
     * Fires when the response CONTAINS a fenced code block ({@code language} narrows to one fence
     * language; blank = any). {@code not} inverts — "must contain code" enforcement.
     */
    @Component
    public static class ContainsCodeRule extends AbstractGuardrail {
        private final String bootLanguage;
        private final boolean bootNot;

        public ContainsCodeRule(ContainsCodeProperties p) {
            super(p.enabled(), GuardrailMode.parse(p.mode()));
            this.bootLanguage = p.language();
            this.bootNot = p.not();
        }

        @Override public String name() { return "contains-code"; }

        /** UX-4: language stays a FREE STRING deliberately - it matches arbitrary fence info
         *  strings (any tag, blank = any), so an invented member list would be the frozen-map
         *  mistake; the build prompt's enum listing is corrected against source. */
        @Override public java.util.List<ParamDescriptor> paramDescriptors() {
            return java.util.List.of(ParamDescriptor.string("language").withDefault(bootLanguage),
                    ParamDescriptor.bool("not").withDefault(bootNot));
        }
        @Override public Set<Stage> stages() { return Set.of(Stage.OUTPUT); }
        @Override public int order() { return 220; }

        @Override
        public GuardrailDecision inspect(GuardrailContext ctx) {
            String language = settings() == null ? bootLanguage
                    : settings().stringParam(name(), "language", bootLanguage);
            boolean not = settings() == null ? bootNot : settings().boolParam(name(), "not", bootNot);
            boolean holds = contents(ctx).stream()
                    .anyMatch(c -> FencedContent.containsCodeFence(c, language.isBlank() ? null : language));
            if (holds != not) {
                return new GuardrailDecision.Block("guardrail_violation",
                        "response " + (not ? "lacks" : "contains") + " a fenced code block");
            }
            return GuardrailDecision.ALLOW;
        }
    }
}
