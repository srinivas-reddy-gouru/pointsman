package dev.pointsman.gateway.routing.bandit;

/**
 * The d=5 feature contract, JVM side — the EXACT mirror of the learner's
 * {@code build_feature_vector} (R1.4 scaling): raw ln(estimated tokens) normalized by
 * ln(128 000) clamped at 1, plus the mutually-exclusive task one-hots. Lockstep with Python is
 * tested implicitly by the LinTS parity fixture, whose contexts are RAW so each side runs its
 * own build. Documented delta (§R5): the gateway samples with its DECISION-TIME token estimate
 * while the learner trains on provider-reported prompt tokens — same signal, both normalized.
 */
public final class LinTSFeatures {

    public static final int D = 5;
    /** ln(128_000) — must equal the Python LOG_PROMPT_NORM literal. */
    public static final double LOG_PROMPT_NORM = 11.7599;

    public static double[] vector(String taskType, double rawLogPromptLength) {
        return new double[] {
                Math.min(1.0, rawLogPromptLength / LOG_PROMPT_NORM),
                "code".equals(taskType) ? 1.0 : 0.0,
                "summarize".equals(taskType) ? 1.0 : 0.0,
                "extract".equals(taskType) ? 1.0 : 0.0,
                "chat".equals(taskType) ? 1.0 : 0.0,
        };
    }

    private LinTSFeatures() { }
}
