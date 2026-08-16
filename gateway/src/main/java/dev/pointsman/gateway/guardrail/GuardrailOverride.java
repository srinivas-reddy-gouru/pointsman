package dev.pointsman.gateway.guardrail;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * A parsed per-request {@code X-Guardrails} header: which guardrails to <strong>skip</strong> for this
 * one call. The value is a comma-separated list of guardrail names to bypass, or {@code none}/{@code off}
 * to bypass every guardrail. Absent/blank means "skip nothing" (all guardrails run).
 *
 * <p>Because skipping a guardrail bypasses a safety control, the header only takes effect when the
 * operator opts in with {@code pointsman.guardrails.allow-request-override=true} (see
 * {@link GuardrailService#resolveOverride}); otherwise it is ignored and counted. The intent is that
 * the override is used by a trusted application/tenant, not exposed to untrusted end users.
 */
public record GuardrailOverride(boolean skipAll, Set<String> skip) {

    /** The "do nothing" override - every guardrail runs as normal. */
    public static final GuardrailOverride NONE = new GuardrailOverride(false, Set.of());

    public GuardrailOverride {
        skip = Set.copyOf(skip);
    }

    /** Parse the {@code X-Guardrails} header value (case-insensitive). */
    public static GuardrailOverride parse(String header) {
        if (header == null || header.isBlank()) {
            return NONE;
        }
        String v = header.trim().toLowerCase(Locale.ROOT);
        if (v.equals("none") || v.equals("off")) {
            return new GuardrailOverride(true, Set.of());
        }
        Set<String> names = Arrays.stream(v.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
        return names.isEmpty() ? NONE : new GuardrailOverride(false, names);
    }

    /** True when this override changes nothing. */
    public boolean isNone() {
        return !skipAll && skip.isEmpty();
    }

    /** Whether the guardrail named {@code name} should be skipped for this request. */
    public boolean shouldSkip(String name) {
        return skipAll || skip.contains(name);
    }
}
