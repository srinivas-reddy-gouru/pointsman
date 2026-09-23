package dev.pointsman.gateway.routing.jev;

import java.util.Set;
import java.util.function.Supplier;

/** Request-local assessment only; never a provider authorization or quality reward. */
public record JevAssessment(String task, String reason) {
    public static final Set<String> TASKS = Set.of("code", "summarize", "extract", "chat", "reasoning", "knowledge", "unknown");

    public static JevAssessment fallback(String reason) { return new JevAssessment(null, reason); }

    /** Explicit request lifetime: retains successes AND abstentions across routing tiers. */
    public static final class Memo {
        private JevAssessment value;
        public synchronized JevAssessment once(Supplier<JevAssessment> classify) {
            if (value == null) {
                try { value = classify.get(); }
                catch (RuntimeException ignored) { value = JevAssessment.fallback("assessment_failed"); }
                if (value == null) value = JevAssessment.fallback("assessment_failed");
            }
            return value;
        }
    }
}
