package dev.pointsman.gateway.guardrail;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * GR-4 — the base every EXTERNAL check extends (a base, not a decorator: rules already extend
 * {@link AbstractGuardrail}, and the external additions are capabilities, not wrapping). Presidio
 * (GR-5) and the partner pack (GR-6) are the coming consumers — the disciplines here propagate:
 *
 * <ul>
 *   <li><b>Per-check timeout</b> — {@code timeout-ms} (default {@value #DEFAULT_TIMEOUT_MS},
 *       Ruling G-E), live-editable like every param. Enforced at the SOCKET level by the transport
 *       (connect+read), so it bounds the caller including the throw path. A timed-out or failed
 *       call is "the check couldn't run": the rule THROWS and GR-1's ruled fail-behavior decides —
 *       effective-ENFORCE fails closed ({@code guardrail_unavailable}), MONITOR fails open with
 *       the GR-2 {@code degraded} disclosure. No private timeout policy.</li>
 *   <li><b>Credentials are GLOBAL-only</b> — read from the global {@code guardrail_settings.params}
 *       snapshot, deliberately NEVER through the tenant-overlay resolver: a tenant-injected
 *       credential or URL is an exfiltration vector wearing a config face (the GR-1
 *       {@code fail_open_on_error} global-only reasoning). Sentinel-guarded at five surfaces by
 *       the pins: no log line, no trace event, no exception message, no response header, no audit
 *       row may carry a credential value.</li>
 *   <li><b>Latency metric</b> — {@code gateway.guardrail.external.duration} tagged by rule, so a
 *       slow external dependency is visible before it becomes a timeout storm.</li>
 * </ul>
 */
public abstract class ExternalGuardrail extends AbstractGuardrail {

    public static final int DEFAULT_TIMEOUT_MS = 3_000;

    private final int bootTimeoutMs;

    protected ExternalGuardrail(boolean enabled, GuardrailMode mode, Integer bootTimeoutMs) {
        super(enabled, mode);
        this.bootTimeoutMs = bootTimeoutMs == null || bootTimeoutMs <= 0 ? DEFAULT_TIMEOUT_MS : bootTimeoutMs;
    }

    /** The live per-check timeout (ms): DB-truth when present, boot fallback otherwise.
     *  Public since GR-7: the health surface shows the budget actually in force beside the
     *  latency percentiles, so the headroom math is honest. */
    public int effectiveTimeoutMs() {
        return settings() == null ? bootTimeoutMs
                : settings().intParam(name(), "timeout-ms", bootTimeoutMs);
    }

    /** The {@code timeout-ms} descriptor, declared ONCE beside the read above so its default
     *  references the same {@code bootTimeoutMs} field the read falls back to - every external
     *  rule includes this rather than restating the shape. */
    protected dev.pointsman.gateway.guardrail.ParamDescriptor timeoutDescriptor() {
        return dev.pointsman.gateway.guardrail.ParamDescriptor.boundedInt("timeout-ms", 1, 30_000)
                .withDefault(bootTimeoutMs);
    }

    /**
     * A credential/endpoint param from the GLOBAL settings row only ({@code null}-safe boot
     * fallback). Deliberately not resolver-routed — see the class Javadoc.
     */
    protected String globalParam(String key, String bootDefault) {
        return settings() == null ? bootDefault : settings().stringParam(name(), key, bootDefault);
    }

    /**
     * An outbound DESTINATION param (review 56 F2), judged on the CALL path. A value from the global settings row is
     * ADMIN-set through the API and must hold a successful decision of the destination policy every time it is used -
     * including a row stored before the rule existed, or one stored while its name did not resolve. The boot default is
     * the operator's deploy-time configuration and is not judged here. A refusal throws, so the rule's own failure
     * posture applies (couldn't-run: enforce blocks, monitor degrades), and the destination receives nothing.
     */
    protected String destination(String key, String bootDefault) {
        String value = globalParam(key, bootDefault);
        if (value != null && !value.isBlank() && !java.util.Objects.equals(value, bootDefault)) {
            dev.pointsman.gateway.registry.EgressPolicy.requireActivationIfActive(value);
        }
        return value;
    }

    /** Record one external call's latency (no-op in bare fixtures). GR-7: p50/p99 are published
     *  (Micrometer percentiles are opt-in per timer) — the health page's headroom math needs the
     *  percentiles, not just the totals. */
    protected void recordLatency(long nanos) {
        if (meters() != null) {
            Timer.builder("gateway.guardrail.external.duration")
                    .description("External guardrail call latency")
                    .tag("name", name())
                    .publishPercentiles(0.5, 0.99)
                    .register(meters())
                    .record(nanos, java.util.concurrent.TimeUnit.NANOSECONDS);
        }
    }
}
