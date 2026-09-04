package dev.pointsman.gateway.guardrail;

import dev.pointsman.gateway.guardrail.settings.GuardrailResolver;
import dev.pointsman.gateway.guardrail.settings.GuardrailSettings;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Base class that wires the config-driven {@code enabled} / {@code mode} for a rule, so concrete rules
 * only implement {@link #name()}, {@link #stages()}, and {@link #inspect}. Subclasses pass the two
 * boot values up from {@code @Value("${pointsman.guardrails.rules.<name>.enabled:true}")} /
 * {@code ...mode:enforce} — these become the BOOT FALLBACK.
 *
 * <h2>P5b — live DB-truth without a restart</h2>
 * {@link #enabled()} and {@link #mode()} read the {@link GuardrailSettings} snapshot on EVERY call
 * (falling back to the boot value when the DB has no row for this rule). The eval loop
 * ({@code GuardrailService.applyInputChain}/{@code applyOutputChain}) already calls these accessors
 * per request, so a committed settings write takes effect on the very next request — no chain
 * rebuild, no restart. The snapshot is injected by Spring via {@link #setGuardrailSettings}; a
 * bare-constructed rule (unit tests) has no snapshot and behaves as pure boot.
 */
public abstract class AbstractGuardrail implements Guardrail {

    private final boolean bootEnabled;
    private final GuardrailMode bootMode;
    /** Injected by Spring on every @Component rule; null in bare unit fixtures → pure boot. */
    private GuardrailSettings settings;
    /** P5c: the tenant clamp — null in bare fixtures (no tenant layer → global only). */
    private GuardrailResolver resolver;

    protected AbstractGuardrail(boolean enabled, GuardrailMode mode) {
        this.bootEnabled = enabled;
        this.bootMode = mode == null ? GuardrailMode.ENFORCE : mode;
    }

    @Autowired(required = false)
    void setGuardrailSettings(GuardrailSettings settings) {
        this.settings = settings;
    }

    @Autowired(required = false)
    void setGuardrailResolver(GuardrailResolver resolver) {
        this.resolver = resolver;
    }

    /** Injected by Spring on every @Component rule; null in bare unit fixtures (nothing counts). */
    private io.micrometer.core.instrument.MeterRegistry meters;

    @Autowired(required = false)
    public void setMeterRegistry(io.micrometer.core.instrument.MeterRegistry meters) {
        this.meters = meters;
    }

    /** The registry, or {@code null} in a bare fixture. */
    protected io.micrometer.core.instrument.MeterRegistry meters() {
        return meters;
    }

    /**
     * Count a DEGRADED evaluation of this rule: a path that returned ALLOW without doing the
     * whole job. No-op in a bare fixture. Tagged by rule and by the reason, so a dashboard can
     * say "the blocked-pattern rule skipped pattern 2 on 300 requests today" - the thing the
     * WARN line could not.
     */
    protected void countDegraded(String reason, String... extraTags) {
        if (meters == null) return;
        var builder = io.micrometer.core.instrument.Counter.builder("pointsman.guardrail.degraded")
                .description("Guardrail evaluations that returned without doing the whole job: "
                        + "the rule, and why. A degraded answer is a counted answer.")
                .tag("rule", name()).tag("reason", reason);
        for (int i = 0; i + 1 < extraTags.length; i += 2) builder = builder.tag(extraTags[i], extraTags[i + 1]);
        builder.register(meters).increment();
    }

    /** The live-settings holder, or {@code null} in a bare unit fixture (read boot defaults). */
    protected GuardrailSettings settings() {
        return settings;
    }

    /** The tenant clamp, or {@code null} in a bare fixture (no tenant overrides → global only). */
    protected GuardrailResolver resolver() {
        return resolver;
    }

    @Override
    public boolean enabled() {
        return settings == null ? bootEnabled : settings.enabledFor(name(), bootEnabled);
    }

    @Override
    public GuardrailMode mode() {
        return settings == null ? bootMode : settings.modeFor(name(), bootMode);
    }
}
