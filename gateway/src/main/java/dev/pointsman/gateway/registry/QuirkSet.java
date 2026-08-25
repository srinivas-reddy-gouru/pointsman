package dev.pointsman.gateway.registry;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The CLOSED per-vendor quirk set (design §9) — the escalation ladder's rung 2. A vendor's small
 * deviation from the OpenAI contract is a <b>flag on its providers row</b>, applied as an
 * independent transform by the generic adapter; it is never an {@code if (vendor == …)} branch.
 *
 * <p><b>Closed means closed:</b> an unknown quirk key or value refuses to parse — loudly, at
 * ChatModel-build time, surfacing as provider-unhealthy. A typo'd quirk must never silently no-op
 * (the operator believes the quirk is active; the provider gets spec-violating requests). Growing
 * the set is a code change to these enums — deliberate, reviewed, tested — not a config free-for-all;
 * if a vendor needs more than a flag can express, that vendor needs a code adapter (rung 5).
 *
 * <p>Fingerprint note: the raw quirks map is already part of the ChatModel cache fingerprint, so
 * editing a quirk on a row rebuilds the client and re-parses this set.
 *
 * <p>Lives in the registry package because it is ROW-CONTRACT vocabulary shared by both planes:
 * the admin plane parses at write time (an invalid quirk never reaches a row), the adapter parses
 * at build time (defense in depth for rows written before a quirk was removed).
 */
public record QuirkSet(
        MaxTokensField maxTokensField,
        StreamUsage streamUsage,
        ReasoningField reasoningField,
        SystemRole systemRole,
        TemperatureClamp temperatureClamp,   // null → no clamp
        ErrorGrammar errorGrammar,
        ReasoningTokens reasoningTokens) {

    /** Where the request's output-token limit goes on the wire. */
    public enum MaxTokensField { MAX_TOKENS, MAX_COMPLETION_TOKENS }

    /** Whether the provider wants {@code stream_options:{"include_usage":true}} on streams. */
    public enum StreamUsage { NONE, STREAM_OPTIONS }

    /** Whether the provider returns {@code reasoning_content} alongside the answer (the R1-style reasoning dialect). */
    public enum ReasoningField { NONE, REASONING_CONTENT }

    /**
     * Which side of {@code completion_tokens} the provider's reasoning tokens live on. Two usage
     * dialects exist, verified live across three vendors (Test A, 2026-08-23; the named census
     * lives in {@code ReasoningTokenAccountingTest} - this file may not name vendors): two of the
     * three INCLUDE reasoning inside {@code completion_tokens} (the OpenAI protocol's own choice,
     * so the default is a no-op for protocol-faithful providers); one EXCLUDES it, folding it
     * only into {@code total_tokens} (measured: prompt 194, completion 1, total 334 - a 41
     * percent cost undercount for anything reading prompt + completion). One rule cannot serve
     * both, hence the flag. On EXCLUDED_FROM_COMPLETION the mapper folds reasoning back into
     * {@code completion_tokens}, normalizing to the included dialect - the same ruling as the
     * prompt-cache normalization on the {@code Usage} DTO: a field that means different things
     * per provider is a worse defect than a field that changes value once.
     */
    public enum ReasoningTokens { INCLUDED_IN_COMPLETION, EXCLUDED_FROM_COMPLETION }

    /** How system messages are conveyed to the provider. */
    public enum SystemRole { SYSTEM, DEVELOPER, PREPEND_USER }

    /** Which error dialect the provider speaks. */
    public enum ErrorGrammar { OPENAI, GOOGLE }

    /** Providers that reject temperatures outside their supported range get them clamped. */
    public record TemperatureClamp(double min, double max) {
        public TemperatureClamp {
            if (min > max) {
                throw new IllegalStateException("temperatureClamp [" + min + ", " + max
                        + "] has min > max");
            }
        }
    }

    /** The no-quirks behavior — byte-identical to the code-backed OpenAI adapter. */
    public static final QuirkSet DEFAULTS = new QuirkSet(MaxTokensField.MAX_TOKENS, StreamUsage.NONE,
            ReasoningField.NONE, SystemRole.SYSTEM, null, ErrorGrammar.OPENAI,
            ReasoningTokens.INCLUDED_IN_COMPLETION);

    /**
     * Parses a providers-row {@code quirks} JSONB map. Unknown keys and unknown values REFUSE —
     * the closed-set contract — with an actionable message naming the allowed values.
     */
    public static QuirkSet parse(Map<String, Object> quirks) {
        if (quirks == null || quirks.isEmpty()) {
            return DEFAULTS;
        }
        MaxTokensField maxTokensField = DEFAULTS.maxTokensField();
        StreamUsage streamUsage = DEFAULTS.streamUsage();
        ReasoningField reasoningField = DEFAULTS.reasoningField();
        SystemRole systemRole = DEFAULTS.systemRole();
        TemperatureClamp clamp = null;
        ErrorGrammar errorGrammar = DEFAULTS.errorGrammar();
        ReasoningTokens reasoningTokens = DEFAULTS.reasoningTokens();

        for (Map.Entry<String, Object> quirk : quirks.entrySet()) {
            switch (quirk.getKey()) {
                case "maxTokensField" -> maxTokensField = enumValue(quirk, MaxTokensField.values());
                case "streamUsage" -> streamUsage = enumValue(quirk, StreamUsage.values());
                case "reasoningField" -> reasoningField = enumValue(quirk, ReasoningField.values());
                case "systemRole" -> systemRole = enumValue(quirk, SystemRole.values());
                case "temperatureClamp" -> clamp = clampValue(quirk.getValue());
                case "errorGrammar" -> errorGrammar = enumValue(quirk, ErrorGrammar.values());
                case "reasoningTokens" -> reasoningTokens = enumValue(quirk, ReasoningTokens.values());
                default -> throw new IllegalStateException("unknown quirk '" + quirk.getKey()
                        + "' - the quirk set is CLOSED (design section 9). Allowed: maxTokensField, "
                        + "streamUsage, reasoningField, systemRole, temperatureClamp, errorGrammar, "
                        + "reasoningTokens. "
                        + "If a vendor needs a new one, that is a code change, not a config value.");
            }
        }
        return new QuirkSet(maxTokensField, streamUsage, reasoningField, systemRole, clamp,
                errorGrammar, reasoningTokens);
    }

    /** Wire value (e.g. {@code "max_completion_tokens"}) → enum constant, or refuse with the menu. */
    private static <E extends Enum<E>> E enumValue(Map.Entry<String, Object> quirk, E[] allowed) {
        String raw = String.valueOf(quirk.getValue());
        for (E candidate : allowed) {
            if (candidate.name().toLowerCase(Locale.ROOT).equals(raw)) {
                return candidate;
            }
        }
        throw new IllegalStateException("quirk '" + quirk.getKey() + "' has unknown value '" + raw
                + "' — allowed: " + List.of(allowed).stream()
                        .map(e -> e.name().toLowerCase(Locale.ROOT)).toList());
    }

    /** {@code [min, max]} (a two-number JSON array) → clamp, or refuse. */
    private static TemperatureClamp clampValue(Object value) {
        if (value instanceof List<?> range && range.size() == 2
                && range.get(0) instanceof Number min && range.get(1) instanceof Number max) {
            return new TemperatureClamp(min.doubleValue(), max.doubleValue());
        }
        throw new IllegalStateException("quirk 'temperatureClamp' must be a two-number array "
                + "[min, max], got: " + value);
    }
}
