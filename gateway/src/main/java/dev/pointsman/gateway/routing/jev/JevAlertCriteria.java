package dev.pointsman.gateway.routing.jev;

import java.time.Duration;

/**
 * The alert policy for the Jev classifier, as VALUES with a source of truth.
 *
 * <p>Prometheus rules cannot read configuration, so the numbers in
 * {@code docker/grafana/alert-rules.yml} are literals. This record is where those literals come
 * from: {@code JevAlertWiringTest} asserts the committed rule text carries exactly these windows,
 * volumes and ratios, and {@code JevAlertCriteriaTest} proves what the predicate does with zero
 * traffic, hint-only traffic, a sustained upstream failure and a missing observation. Change a
 * threshold here and the YAML must follow, or the build is red; change the YAML alone and it is
 * red the other way.
 *
 * <p>Two things the predicates refuse to do. They never divide an intentional skip, a valid
 * abstention or a hint into the failure ratio - only {@code outcome="failed"} and
 * {@code outcome="refused"} are numerators, over the population that could have failed or been
 * refused. And they never read an absent observation as healthy: a {@code null} count is
 * {@link Verdict#UNKNOWN}, and an enabled strategy with no decision series at all is a firing
 * condition of its own ({@link #telemetryMissing}).
 *
 * @param window            the evaluation window the rates are computed over
 * @param minimumAttempts   below this many events in the window, no ratio alert fires: a single
 *                          failed probe at 3 a.m. is not an outage
 * @param failedRatio       failed invocations over admitted attempts, strictly above which the
 *                          dependency alert fires
 * @param refusedRatio      admission refusals over all invocations, strictly above which the
 *                          admission alert fires
 * @param telemetryAbsentFor how long an enabled strategy may show no decision series before the
 *                          telemetry alert fires
 */
public record JevAlertCriteria(Duration window, long minimumAttempts, double failedRatio, double refusedRatio,
                               Duration telemetryAbsentFor) {

    /** The numbers the shipped alert rules carry. */
    public static final JevAlertCriteria SHIPPED = new JevAlertCriteria(
            Duration.ofMinutes(10), 20, 0.5, 0.5, Duration.ofMinutes(15));

    public enum Verdict { FIRING, QUIET, INSUFFICIENT_TRAFFIC, UNKNOWN }

    public JevAlertCriteria {
        if (window == null || window.isNegative() || window.isZero()) throw new IllegalArgumentException("window");
        if (minimumAttempts < 1) throw new IllegalArgumentException("minimumAttempts");
        if (!(failedRatio > 0 && failedRatio <= 1) || !(refusedRatio > 0 && refusedRatio <= 1)) {
            throw new IllegalArgumentException("ratios are in (0, 1]");
        }
        if (telemetryAbsentFor == null || telemetryAbsentFor.isNegative()) throw new IllegalArgumentException("telemetryAbsentFor");
    }

    /**
     * The dependency alert: failed invocations over ADMITTED attempts in the window.
     *
     * @param attemptsInWindow {@code increase(pointsman_jev_calls_total[window])}, null when absent
     * @param failedInWindow   {@code increase(pointsman_jev_invocations_total{outcome="failed"}[window])}
     */
    public Verdict dependencyFailing(Long attemptsInWindow, Long failedInWindow) {
        return ratio(attemptsInWindow, failedInWindow, failedRatio);
    }

    /**
     * The admission alert: this process refusing (capacity, rate, lifetime cap, breaker) over ALL
     * invocations in the window - skips and hints included in the denominator, because a refusal
     * is measured against what asked, not against what got through.
     *
     * @param invocationsInWindow {@code increase(pointsman_jev_invocations_total[window])}
     * @param refusedInWindow     {@code ... {outcome="refused"} ...}
     */
    public Verdict admissionRefusing(Long invocationsInWindow, Long refusedInWindow) {
        return ratio(invocationsInWindow, refusedInWindow, refusedRatio);
    }

    /**
     * The telemetry alert: the strategy bean is wired ({@code pointsman_jev_enabled == 1}) and yet
     * no decision series exists. Off is quiet; unknown enablement is unknown, never quiet.
     */
    public Verdict telemetryMissing(Boolean enabledSeen, Boolean decisionsSeriesPresent) {
        if (enabledSeen == null) return Verdict.UNKNOWN;
        if (!enabledSeen) return Verdict.QUIET;
        if (decisionsSeriesPresent == null) return Verdict.UNKNOWN;
        return decisionsSeriesPresent ? Verdict.QUIET : Verdict.FIRING;
    }

    private Verdict ratio(Long denominator, Long numerator, double threshold) {
        if (denominator == null || numerator == null) return Verdict.UNKNOWN;
        if (denominator < 0 || numerator < 0 || numerator > denominator) return Verdict.UNKNOWN;
        if (denominator < minimumAttempts) return Verdict.INSUFFICIENT_TRAFFIC;
        return (double) numerator / denominator > threshold ? Verdict.FIRING : Verdict.QUIET;
    }

    /** The PromQL range spelling of {@link #window()}, e.g. {@code 10m}. */
    public String windowLabel() { return window.toMinutes() + "m"; }

    /** The {@code for:} spelling of {@link #telemetryAbsentFor()}. */
    public String telemetryAbsentLabel() { return telemetryAbsentFor.toMinutes() + "m"; }
}
