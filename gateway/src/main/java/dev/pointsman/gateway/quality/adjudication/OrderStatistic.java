package dev.pointsman.gateway.quality.adjudication;

import org.apache.commons.math3.distribution.BinomialDistribution;

import java.util.Arrays;

/**
 * Exact, distribution-free confidence bounds for a population QUANTILE from order statistics (the classical binomial
 * construction; no normality, no bootstrap, nothing about the latency distribution assumed).
 *
 * <p>For n independent observations sorted x(1) &lt;= ... &lt;= x(n), the number below the true q-quantile is
 * Binomial(n, q). So {@code P(x(j) <= xi_q) = P(Bin(n, q) >= j)} and {@code P(x(k) >= xi_q) = P(Bin(n, q) <= k - 1)}.
 * At a two-sided level 1 - alpha the lower bound is x(j) for the LARGEST j with {@code F(j - 1) <= alpha/2} and the
 * upper bound is x(k) for the SMALLEST k with {@code F(k - 1) >= 1 - alpha/2}, F the Binomial(n, q) CDF. Each side
 * then holds with probability at least 1 - alpha/2, so the pair holds with at least 1 - alpha. Conservative by
 * construction: the coverage is at least nominal for every continuous or discrete distribution.
 *
 * <p>Too few observations for a side is not a number: that side is null (unbounded), which no gate can pass.
 */
public final class OrderStatistic {

    private OrderStatistic() {
    }

    public record Interval(long n, double quantile, double alpha, Double lower, Double upper) {
    }

    public static Interval twoSided(double[] values, double quantile, double alpha) {
        if (values == null || values.length == 0) {
            throw new IllegalArgumentException("no observations: an empty sample has no quantile interval");
        }
        if (!(quantile > 0.0 && quantile < 1.0)) {
            throw new IllegalArgumentException("quantile must be in (0, 1)");
        }
        if (!(alpha > 0.0 && alpha < 1.0)) {
            throw new IllegalArgumentException("alpha must be in (0, 1)");
        }
        double[] x = values.clone();
        for (double v : x) {
            if (!Double.isFinite(v)) {
                throw new IllegalArgumentException("observations must be finite");
            }
        }
        Arrays.sort(x);
        int n = x.length;
        BinomialDistribution bin = new BinomialDistribution(null, n, quantile);
        Double lower = null;
        for (int j = n; j >= 1; j--) {               // largest j with F(j - 1) <= alpha/2
            if (bin.cumulativeProbability(j - 1) <= alpha / 2.0) {
                lower = x[j - 1];
                break;
            }
        }
        Double upper = null;
        for (int k = 1; k <= n; k++) {               // smallest k with F(k - 1) >= 1 - alpha/2
            if (bin.cumulativeProbability(k - 1) >= 1.0 - alpha / 2.0) {
                upper = x[k - 1];
                break;
            }
        }
        return new Interval(n, quantile, alpha, lower, upper);
    }
}
