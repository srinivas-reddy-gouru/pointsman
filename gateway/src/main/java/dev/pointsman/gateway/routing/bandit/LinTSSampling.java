package dev.pointsman.gateway.routing.bandit;

import java.util.List;
import java.util.Map;
import java.util.random.RandomGenerator;

/**
 * In-process Linear Thompson Sampling (R5, docs/project/research/bandit-routing-research.md §R5) — the JVM half
 * of the gateway-side architecture: the learner publishes per-arm θ̂ and L = chol(A⁻¹)
 * PRECOMPUTED, so selection here is d gaussians and a lower-triangular matvec per arm:
 *
 * <pre>θ̃ = θ̂ + v·L·z,   score = θ̃ᵀx,   pick argmax</pre>
 *
 * Stochastic like Thompson (explores via posterior width — v is the knob), contextual like
 * LinUCB. A NEW sampler with its OWN parity gate: {@code LinTSSamplingParityTest} proves this
 * matches the Python reference distributionally (fixture over RAW contexts, so the feature
 * build below is lockstep-tested implicitly). Cold start (no published state) mirrors the
 * learner's own prior: θ̂ = 0, L = I — pure v·z noise, uniform-ish over arms.
 */
public final class LinTSSampling {

    /** One arm's published LinTS state: θ̂ and the lower-triangular L = chol(A⁻¹). */
    public record Arm(double[] theta, double[][] chol) {

        /** The learner's cold-start prior (A = I, b = 0): θ̂ = 0, L = I. */
        public static Arm prior(int d) {
            double[][] identity = new double[d][d];
            for (int i = 0; i < d; i++) {
                identity[i][i] = 1.0;
            }
            return new Arm(new double[d], identity);
        }
    }

    /** Samples θ̃ per candidate and returns the argmax-score arm id. */
    public static String select(RandomGenerator rng, List<String> candidates,
                                Map<String, Arm> arms, double[] x, double v) {
        return select(rng, candidates, arms, x, v, arm -> 1.0);
    }

    /**
     * REQ-S7-01/02 overload: a per-arm <b>selection weight</b> (the deprecated-penalty, default 0.5)
     * applied to the LinTS score. Unlike Thompson's θ ∈ [0,1], a LinTS score is an unbounded real
     * (θ̃ᵀx), so a MULTIPLIER would be unsound (halving a negative score raises it). The correct analog
     * is <b>additive in log-space</b>: {@code score += ln(w)}. ln(w) &lt; 0 for w &lt; 1 monotonically
     * lowers <em>every</em> score, ln(1) = 0 is a no-op (the parity gate still holds — a weight of 1.0
     * everywhere is byte-identical to plain {@code select}), and a finite subtraction never excludes a
     * sole arm. The sampled θ̃ and the published state are untouched: policy shapes choice, never reward.
     */
    public static String select(RandomGenerator rng, List<String> candidates,
                                Map<String, Arm> arms, double[] x, double v,
                                java.util.function.Function<String, Double> selectionWeight) {
        String best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        int d = x.length;
        for (String armId : candidates) {
            Arm arm = arms.getOrDefault(armId, Arm.prior(d));
            double[] z = new double[d];
            for (int i = 0; i < d; i++) {
                z[i] = rng.nextGaussian();
            }
            double score = 0.0;
            for (int i = 0; i < d; i++) {
                // θ̃_i = θ̂_i + v·(L·z)_i  — L lower-triangular, so the matvec stops at j ≤ i.
                double lz = 0.0;
                for (int j = 0; j <= i; j++) {
                    lz += arm.chol()[i][j] * z[j];
                }
                score += (arm.theta()[i] + v * lz) * x[i];
            }
            score += Math.log(selectionWeight.apply(armId));   // policy weight, additive in log-space
            if (score > bestScore) {
                bestScore = score;
                best = armId;
            }
        }
        return best;
    }

    private LinTSSampling() { }
}
