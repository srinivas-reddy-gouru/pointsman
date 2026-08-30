package dev.pointsman.gateway.guardrail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/**
 * The durable evidence tap for guardrail decisions — the data-plane cousin of the admin audit
 * trail. Called synchronously from {@code GuardrailService}'s decision points (block / applied
 * redaction / monitor flag); rows are written asynchronously via the fail-safe
 * {@link GuardrailEventRecorder}.
 *
 * <p>Sampled by {@code pointsman.guardrails.audit-sample-rate} — <b>default 1.0</b>: blocks are rare and
 * high-value, so every one is recorded out of the box; operators running high-volume monitor-mode
 * flags or redactions can sample down. Best-effort at this boundary too: an audit failure never
 * affects the guardrail decision it records.
 */
@Component
public class GuardrailAuditor {

    private static final Logger log = LoggerFactory.getLogger(GuardrailAuditor.class);

    private final double sampleRate;
    private final GuardrailEventRecorder recorder;
    private final DoubleSupplier random;

    @Autowired
    public GuardrailAuditor(@Value("${pointsman.guardrails.audit-sample-rate:1.0}") double sampleRate,
                            GuardrailEventRecorder recorder) {
        this(sampleRate, recorder, () -> ThreadLocalRandom.current().nextDouble());
    }

    /** Test seam: an injectable random source so sampling decisions are deterministic. */
    GuardrailAuditor(double sampleRate, GuardrailEventRecorder recorder, DoubleSupplier random) {
        this.sampleRate = sampleRate;
        this.recorder = recorder;
        this.random = random;
    }

    /** The configured verdict sample rate, for projections that must not restate the default. */
    public double sampleRate() {
        return sampleRate;
    }

    /** A never-recording instance for tests that construct {@code GuardrailService} directly. */
    public static GuardrailAuditor disabled() {
        return new GuardrailAuditor(0.0, null, () -> 1.0);
    }

    /**
     * Records one guardrail decision. {@code detail} must be non-sensitive (rule code, match
     * metadata) — never the matched content; callers own that discipline, this class owns the
     * sampling + fail-safety.
     */
    public void record(String tenantId, String guardrailName, String stage, String action,
                       GuardrailMode mode, Map<String, Object> detail) {
        if (random.getAsDouble() >= sampleRate) {
            return;
        }
        recordAlways(tenantId, guardrailName, stage, action, mode, detail);
    }

    /**
     * GR-7: the sampling-EXEMPT write — for events that are rare and high-value enough that a
     * sampled trail would lie (degradations: the health page claims "counts are exact, not
     * sampled", and {@code audit-sample-rate} must not be able to make that false). The blocks-at-1.0
     * default made structural: no rate, however configured, touches this path. Same fail-safety as
     * {@link #record} — evidence is best-effort, never load-bearing.
     */
    public void recordAlways(String tenantId, String guardrailName, String stage, String action,
                             GuardrailMode mode, Map<String, Object> detail) {
        try {
            recorder.record(new GuardrailEvent(tenantId, guardrailName, stage, action,
                    mode.name().toLowerCase(), detail));
        } catch (RuntimeException e) {
            // A block still blocks, a redaction still redacts — evidence is best-effort.
            log.warn("Guardrail audit failed (non-fatal): {}", e.getMessage());
        }
    }
}
