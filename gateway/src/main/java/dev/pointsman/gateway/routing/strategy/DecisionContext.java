package dev.pointsman.gateway.routing.strategy;

import dev.pointsman.gateway.routing.bandit.LinTSFeatures;

/**
 * The decision-time context a learning strategy sampled with (September 2026 review, F03 and
 * F08): the feature schema, the task type, the raw {@code ln(estimated prompt tokens)} and the
 * exact vector built from them. Captured ONCE at decision time and carried, unchanged, into the
 * decision log and into every reward event of that decision (completion, failure, feedback), so
 * the learner receives the x it was decided with rather than one reconstructed later from the
 * provider's prompt count. Those counts are an OUTCOME measure: tokenizers, formatting and
 * truncation make them differ from the decision-time estimate, and an outcome must never
 * silently replace the context.
 *
 * <p>Whether a late quality signal should correct the earlier reward or train a separate
 * predictor (R7) is NOT decided by this record; it only makes either possible.
 */
public record DecisionContext(String schema, String taskType, double logPromptLength, double[] x) {

    /** The feature schema in force: {@link LinTSFeatures#vector} over (task type, ln tokens). */
    public static final String SCHEMA = "lints-v1";

    public static DecisionContext of(String taskType, int estimatedPromptTokens) {
        double raw = Math.log(Math.max(1, estimatedPromptTokens));
        return new DecisionContext(SCHEMA, taskType, raw, LinTSFeatures.vector(taskType, raw));
    }
}
