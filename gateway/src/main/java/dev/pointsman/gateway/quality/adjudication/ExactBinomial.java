package dev.pointsman.gateway.quality.adjudication;

import org.apache.commons.math3.distribution.BetaDistribution;

/**
 * Exact (Clopper-Pearson) binomial confidence bounds, from the Beta quantile in Apache Commons Math 3.6.1.
 *
 * <p>For {@code x} successes in {@code n} independent Bernoulli trials and a two-sided level {@code 1 - alpha}:
 * lower = Beta(x, n-x+1).quantile(alpha/2) (0 when x = 0); upper = Beta(x+1, n-x).quantile(1-alpha/2) (1 when
 * x = n). Conservative by construction: coverage is at least the nominal level for every true proportion.
 *
 * <p>Refuses what the method does not support instead of returning a number: n &lt;= 0 (no evidence is not an
 * interval), x outside [0, n], and alpha outside (0, 1). Independence is the CALLER's precondition, enforced by
 * {@link Adjudicator} (duplicated tasks and declared clusters are refused there).
 */
public final class ExactBinomial {

    /** Inverse-CDF accuracy handed to Commons Math (its default, 1e-9, is coarser than the fixture checks). */
    static final double INVERSE_ACCURACY = 1e-14;

    private ExactBinomial() {
    }

    public record Interval(long successes, long trials, double alpha, double lower, double upper) {
    }

    public static Interval twoSided(long successes, long trials, double alpha) {
        if (trials <= 0) {
            throw new IllegalArgumentException("no trials: an empty cell has no interval");
        }
        if (successes < 0 || successes > trials) {
            throw new IllegalArgumentException("successes must be in [0, trials]");
        }
        if (!(alpha > 0.0 && alpha < 1.0)) {
            throw new IllegalArgumentException("alpha must be in (0, 1)");
        }
        double lower = successes == 0 ? 0.0
                : new BetaDistribution(null, successes, trials - successes + 1.0, INVERSE_ACCURACY)
                        .inverseCumulativeProbability(alpha / 2.0);
        double upper = successes == trials ? 1.0
                : new BetaDistribution(null, successes + 1.0, trials - successes, INVERSE_ACCURACY)
                        .inverseCumulativeProbability(1.0 - alpha / 2.0);
        return new Interval(successes, trials, alpha, lower, upper);
    }
}
