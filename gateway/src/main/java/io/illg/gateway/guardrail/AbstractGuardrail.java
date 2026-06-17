package io.illg.gateway.guardrail;

/**
 * Base class that wires the config-driven {@code enabled} / {@code mode} for a rule, so concrete rules
 * only implement {@link #name()}, {@link #stages()}, and {@link #inspect}. Subclasses pass the two
 * values up from {@code @Value("${illg.guardrails.rules.<name>.enabled:true}")} /
 * {@code ...mode:enforce}.
 */
public abstract class AbstractGuardrail implements Guardrail {

    private final boolean enabled;
    private final GuardrailMode mode;

    protected AbstractGuardrail(boolean enabled, GuardrailMode mode) {
        this.enabled = enabled;
        this.mode = mode == null ? GuardrailMode.ENFORCE : mode;
    }

    @Override
    public boolean enabled() {
        return enabled;
    }

    @Override
    public GuardrailMode mode() {
        return mode;
    }
}
