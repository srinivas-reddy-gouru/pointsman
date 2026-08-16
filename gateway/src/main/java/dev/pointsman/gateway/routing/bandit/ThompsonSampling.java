package dev.pointsman.gateway.routing.bandit;

import java.util.List;
import java.util.random.RandomGenerator;

/**
 * In-process Bernoulli Thompson Sampling — the faithful JVM port of the policy service's
 * {@code ThompsonSampler} (WP3 slice 1b). For each candidate arm, draw θ ~ Beta(α, β) from the
 * arm's posterior and pick the argmax; exploration emerges from posterior uncertainty. An arm
 * with no published posterior samples from Beta(1,1) — the SAME uniform cold-start prior the
 * Python sampler applies in {@code _ensure_arm}, so "parameters absent" is not a separate
 * defaults path, it is the sampler's own prior.
 *
 * <p>Fidelity is enforced by {@code ThompsonSamplingParityTest}: 10,000 draws against fixed
 * posteriors must match the committed output of the actual Python sampler by two-sample
 * chi-squared (α = 0.001) — a bandit that samples wrong explores wrong, invisibly.
 *
 * <p>Beta sampling is hand-rolled (no math-lib dependency) via two Gamma draws,
 * X ~ Gamma(α), Y ~ Gamma(β), θ = X/(X+Y), with Gamma by Marsaglia &amp; Tsang (2000) for
 * shape ≥ 1 and the standard U^{1/α} boost for shape &lt; 1. Callers supply the
 * {@link RandomGenerator}: production passes {@code ThreadLocalRandom.current()} (contention-free
 * under virtual threads), tests pass a seeded generator for determinism.
 */
public final class ThompsonSampling {

    /** One arm's Beta posterior. {@link #UNIFORM} is the Beta(1,1) cold-start prior. */
    public record Beta(double alpha, double beta) {
        public static final Beta UNIFORM = new Beta(1.0, 1.0);
    }

    /** A selection: the chosen arm and whether it was exploration (≠ highest posterior mean). */
    public record Selection(String armId, boolean exploration) { }

    /**
     * Samples θ per candidate from {@code posteriorFor} and returns the argmax arm.
     *
     * @param candidates   arm ids in candidate order (ties in θ resolve to the earlier arm —
     *                     a measure-zero event for continuous draws)
     * @param posteriorFor the arm's published posterior, or {@link Beta#UNIFORM} when absent
     */
    public static Selection select(RandomGenerator rng, List<String> candidates,
                                   java.util.function.Function<String, Beta> posteriorFor) {
        return select(rng, candidates, posteriorFor, arm -> 1.0);
    }

    /**
     * REQ-S7-01/02 overload: a per-arm <b>selection weight</b> (a policy multiplier, e.g. the
     * deprecated-penalty 0.5) applied to the drawn θ <b>around</b> the sampler — the parity-tested draw
     * ({@link #sampleBeta}) is untouched, so a weight of 1.0 everywhere is byte-identical to the plain
     * {@code select} (the parity gate still holds). θ ∈ [0,1], so a weight &lt; 1 monotonically lowers the
     * arm's chance; it never drives selection to literal zero (a sole arm still wins, {@code best} starting
     * at −∞), and it NEVER touches the posterior — lifecycle shapes choice, never learned reward.
     */
    public static Selection select(RandomGenerator rng, List<String> candidates,
                                   java.util.function.Function<String, Beta> posteriorFor,
                                   java.util.function.Function<String, Double> selectionWeight) {
        String chosen = null;
        double best = Double.NEGATIVE_INFINITY;
        String greedy = null;
        double bestMean = Double.NEGATIVE_INFINITY;
        for (String arm : candidates) {
            Beta p = posteriorFor.apply(arm);
            double w = selectionWeight.apply(arm);
            double theta = sampleBeta(rng, p.alpha(), p.beta()) * w;
            if (theta > best) {
                best = theta;
                chosen = arm;
            }
            double mean = (p.alpha() / (p.alpha() + p.beta())) * w;
            if (mean > bestMean) {
                bestMean = mean;
                greedy = arm;
            }
        }
        return new Selection(chosen, !chosen.equals(greedy));
    }

    /** θ ~ Beta(α, β) via two Gamma draws. */
    static double sampleBeta(RandomGenerator rng, double alpha, double beta) {
        double x = sampleGamma(rng, alpha);
        double y = sampleGamma(rng, beta);
        return x / (x + y);
    }

    /**
     * X ~ Gamma(shape, 1) — Marsaglia &amp; Tsang's squeeze method for shape ≥ 1; for shape &lt; 1,
     * draw Gamma(shape+1) and multiply by U^{1/shape} (the standard boost identity).
     */
    static double sampleGamma(RandomGenerator rng, double shape) {
        if (shape < 1.0) {
            double u = rng.nextDouble();
            return sampleGamma(rng, shape + 1.0) * Math.pow(u, 1.0 / shape);
        }
        double d = shape - 1.0 / 3.0;
        double c = 1.0 / Math.sqrt(9.0 * d);
        while (true) {
            double x;
            double v;
            do {
                x = rng.nextGaussian();
                v = 1.0 + c * x;
            } while (v <= 0.0);
            v = v * v * v;
            double u = rng.nextDouble();
            // Squeeze first (cheap accept), full log check second.
            if (u < 1.0 - 0.0331 * x * x * x * x) {
                return d * v;
            }
            if (Math.log(u) < 0.5 * x * x + d * (1.0 - v + Math.log(v))) {
                return d * v;
            }
        }
    }

    private ThompsonSampling() { }
}
