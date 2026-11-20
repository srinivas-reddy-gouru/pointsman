package dev.pointsman.gateway.guardrail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

/**
 * Persists {@link GuardrailEvent} rows off the request hot path — the async fail-safe recorder
 * pattern: a persistence failure is logged and swallowed, never propagated. A block still blocks,
 * a redaction still redacts, whether or not its evidence row could be written.
 */
@Component
public class GuardrailEventRecorder {

    private static final Logger log = LoggerFactory.getLogger(GuardrailEventRecorder.class);

    private final GuardrailEventRepository events;

    public GuardrailEventRecorder(GuardrailEventRepository events) {
        this.events = events;
    }

    @Async
    public void record(GuardrailEvent event) {
        try {
            events.save(event);
        } catch (Exception e) {
            log.warn("Guardrail event write failed (non-fatal): {}", e.getMessage());
        }
    }
}
