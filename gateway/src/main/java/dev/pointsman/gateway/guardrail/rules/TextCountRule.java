package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.guardrail.AbstractGuardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;

import java.util.Set;

/**
 * GR-3 Pack 1 — the shared shape of the three COUNT checks ({@code char-count} / {@code word-count}
 * / {@code sentence-count}): measure the full conversation, fire when the count falls OUTSIDE the
 * configured {@code [min, max]} range ({@code min} ≤ 0 = no floor; {@code max} ≤ 0 = no ceiling —
 * both unset = the rule is a no-op, never fire-on-emptiness). One subclass per measure keeps the
 * per-rule name/params/tenant-clamp surface (a rule IS its name in the settings store).
 *
 * <p>Ruling G-C: all three ship {@code enabled:false}.
 */
abstract class TextCountRule extends AbstractGuardrail {

    private final int bootMin;
    private final int bootMax;

    protected TextCountRule(boolean enabled, GuardrailMode mode, int bootMin, int bootMax) {
        super(enabled, mode);
        this.bootMin = bootMin;
        this.bootMax = bootMax;
    }

    /** The measure (chars / words / sentences) over the joined conversation text. */
    abstract long measure(String text);

    /** UX-4: shared by char-/word-/sentence-count. Both live; max is tenant MIN-clamped
     *  (effectiveIntParam); min is GLOBAL-only by the Pack-1 ruling (floor direction inverts),
     *  so its clamp is NONE - the tenant layer never touches it. Zero or below means off. */
    @Override public java.util.List<dev.pointsman.gateway.guardrail.ParamDescriptor> paramDescriptors() {
        return java.util.List.of(
                dev.pointsman.gateway.guardrail.ParamDescriptor.boundedInt("min", 0, 10_000_000)
                        .withDefault(bootMin),
                // 0 means NO CEILING for the count rules (see evaluate: `max > 0` gates the check)
                // and 0 is the shipped default, so it must be declared unset or the MIN clamp
                // resolves every tenant ceiling to "unlimited" and the rule can never fire.
                dev.pointsman.gateway.guardrail.ParamDescriptor.boundedInt("max", 0, 10_000_000,
                        dev.pointsman.gateway.guardrail.ParamDescriptor.Clamp.MIN, 0)
                        .withDefault(bootMax));
    }

    @Override public Set<Stage> stages() { return Set.of(Stage.INPUT); }
    @Override public int order() { return 130; }   // counts are the cheapest checks — run first

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        // min is GLOBAL-only by design: the existing tenant param clamp is MIN-direction ("lower =
        // stricter" — correct for a ceiling), but for a FLOOR the tighten direction is RAISE, which
        // that clamp would invert into loosening. A floor-direction clamp is a resolver design
        // question, not a check-pack inclusion (the N-2 gate discipline).
        int min = settings() == null ? bootMin : settings().intParam(name(), "min", bootMin);
        // max rides the established MaxMessagesRule idiom: global (settings-or-boot), then the P5c
        // tenant clamp — a tenant may only LOWER the ceiling (tighten), never raise it. A context
        // carrying a scope path resolves along it; a null path resolves by string, as always.
        int globalMax = settings() == null ? bootMax : settings().intParam(name(), "max", bootMax);
        Integer unsetMax = dev.pointsman.gateway.guardrail.ParamDescriptor.unsetOf(paramDescriptors(), "max");
        int max = resolver() == null ? globalMax
                : ctx.scopePath() != null
                ? resolver().effectiveIntParamAt(name(), "max", globalMax, ctx.scopePath(), unsetMax)
                : resolver().effectiveIntParam(name(), "max", globalMax, ctx.tenantId(), unsetMax);
        if (min <= 0 && max <= 0) {
            return GuardrailDecision.ALLOW;
        }
        long n = measure(TextChecks.joined(ctx.request().messages()));
        if (min > 0 && n < min) {
            return new GuardrailDecision.Block("guardrail_violation",
                    name() + " below the configured minimum (" + n + " < " + min + ")");
        }
        if (max > 0 && n > max) {
            return new GuardrailDecision.Block("guardrail_violation",
                    name() + " above the configured maximum (" + n + " > " + max + ")");
        }
        return GuardrailDecision.ALLOW;
    }
}
