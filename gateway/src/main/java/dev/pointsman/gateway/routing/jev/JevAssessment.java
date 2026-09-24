package dev.pointsman.gateway.routing.jev;

import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Request-local assessment only; never a provider authorization or quality reward.
 *
 * @param task the task-v1 label that will be looked up in the operator ranking, or {@code null}
 *             when no label is applied - the reason then says why
 * @param code the closed reason: {@link JevReason#CLASSIFIED} / {@link JevReason#HINT} beside a
 *             task, any other reason beside {@code null}
 */
public record JevAssessment(String task, JevReason code) {
    public static final Set<String> TASKS = Set.of("code", "summarize", "extract", "chat", "reasoning", "knowledge", "unknown");

    public JevAssessment {
        if (code == null) throw new IllegalArgumentException("an assessment carries a reason");
        boolean applied = code.category() == JevReason.Category.CLASSIFIED;
        if (applied != (task != null)) {
            throw new IllegalArgumentException("a task rides only with a CLASSIFIED reason: " + code);
        }
    }

    /** The label of {@link #code()} - what provenance and the how-to spell it. */
    public String reason() { return code.label(); }

    public static JevAssessment fallback(JevReason reason) { return new JevAssessment(null, reason); }

    public static JevAssessment classified(String task, JevReason how) { return new JevAssessment(task, how); }

    /**
     * Explicit request lifetime: retains successes AND abstentions across routing tiers, so one
     * request costs at most one remote call however many times the router decides for it.
     */
    public static final class Memo {
        // A ReentrantLock, not synchronized: once() holds the lock across the remote call (that is
        // the point - one call per request), and the gateway runs on virtual threads, where a
        // thread blocked inside a monitor pins its carrier on JDK 21. A j.u.c lock parks instead.
        private final ReentrantLock lock = new ReentrantLock();
        private JevAssessment value;

        public JevAssessment once(Supplier<JevAssessment> classify) {
            lock.lock();
            try {
                if (value == null) {
                    try { value = classify.get(); }
                    catch (RuntimeException ignored) { value = JevAssessment.fallback(JevReason.ASSESSMENT_FAILED); }
                    if (value == null) value = JevAssessment.fallback(JevReason.ASSESSMENT_FAILED);
                }
                return value;
            } finally {
                lock.unlock();
            }
        }

        /**
         * Settles the memo with a skip decided BEFORE the strategy runs (the router knows the
         * request declares tools; the strategy does not see the request). Idempotent: an earlier
         * value - including an earlier skip - stands, so a re-entered tier cannot flip it.
         */
        public void resolveSkip(JevReason reason) {
            if (reason.category() != JevReason.Category.SKIPPED) {
                throw new IllegalArgumentException("a pre-decided skip is a SKIPPED reason, not " + reason);
            }
            lock.lock();
            try {
                if (value == null) value = JevAssessment.fallback(reason);
            } finally {
                lock.unlock();
            }
        }

        /** The settled assessment, or {@code null} while nothing has decided it. */
        public JevAssessment settled() {
            lock.lock();
            try { return value; } finally { lock.unlock(); }
        }
    }
}
