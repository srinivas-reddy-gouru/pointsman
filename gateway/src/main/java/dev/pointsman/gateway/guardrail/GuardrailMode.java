package dev.pointsman.gateway.guardrail;

import java.util.Locale;

/**
 * How a {@link Guardrail}'s decision is applied. The safe-rollout knob: enable a new guardrail in
 * {@link #MONITOR} first, watch the {@code gateway.guardrail.flags} metric, then flip to {@link #ENFORCE}.
 */
public enum GuardrailMode {
    /** Blocks/redacts for real. */
    ENFORCE,
    /** Shadow mode: never blocks or mutates — only logs and emits a flag metric. */
    MONITOR;

    /** Lenient parse of a config value; unknown/blank defaults to {@link #ENFORCE}. */
    public static GuardrailMode parse(String value) {
        if (value == null || value.isBlank()) {
            return ENFORCE;
        }
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "monitor", "shadow", "observe", "log", "log-only" -> MONITOR;
            default -> ENFORCE;
        };
    }
}
