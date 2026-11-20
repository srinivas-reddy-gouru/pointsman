package dev.pointsman.gateway.quality.judge;

import dev.pointsman.gateway.quality.QualityOutcome;
import dev.pointsman.gateway.quality.adjudication.ExactBinomial;

import java.util.List;

/**
 * How far a judge can be trusted on a REVIEWED calibration set: the judge's verdict on each item (twice, with the
 * candidate answers in both orders where the rubric compares answers) against a reviewed gold label.
 *
 * <p>False acceptance (judge passes a gold failure) is the dangerous error - it is how a cheaper, worse model would
 * look qualified - so its exact UPPER bound is what decides. Order inconsistency (the verdict flips with presentation
 * order) and abstention are reported beside it. {@link Report#calibrated} requires enough gold failures to bound false
 * acceptance at all, an upper bound within the declared ceiling, and bounded order inconsistency. Even a calibrated
 * judge stays a PROXY in this release: its namespace never feeds qualification.
 */
public final class JudgeCalibration {

    public record Item(QualityOutcome gold, QualityOutcome judgeOrderA, QualityOutcome judgeOrderB) {
    }

    public record Report(int items, int goldFailures, int falseAcceptances, double falseAcceptanceUpper,
                         int goldSuccesses, int falseRejections, int orderInconsistent, double orderInconsistencyUpper,
                         int abstentions, boolean calibrated, String statement) {
    }

    private JudgeCalibration() {
    }

    public static Report evaluate(List<Item> items, double maxFalseAcceptance, double maxOrderInconsistency,
                                  int minGoldFailures, double alpha) {
        int failures = 0, falseAccept = 0, successes = 0, falseReject = 0, inconsistent = 0, abstain = 0, decided = 0;
        for (Item i : items) {
            if (i.judgeOrderA() == QualityOutcome.UNKNOWN || i.judgeOrderB() == QualityOutcome.UNKNOWN) {
                abstain++;
                continue;
            }
            decided++;
            if (i.judgeOrderA() != i.judgeOrderB()) {
                inconsistent++;
            }
            boolean judgedPass = i.judgeOrderA() == QualityOutcome.SUCCESS || i.judgeOrderB() == QualityOutcome.SUCCESS;
            if (i.gold() == QualityOutcome.FAILURE) {
                failures++;
                if (judgedPass) falseAccept++;      // a pass in EITHER order is an acceptance
            } else if (i.gold() == QualityOutcome.SUCCESS) {
                successes++;
                if (!judgedPass) falseReject++;
            }
        }
        double farUpper = failures == 0 ? 1.0 : ExactBinomial.twoSided(falseAccept, failures, alpha).upper();
        double orderUpper = decided == 0 ? 1.0 : ExactBinomial.twoSided(inconsistent, decided, alpha).upper();
        boolean calibrated = failures >= minGoldFailures && farUpper <= maxFalseAcceptance
                && orderUpper <= maxOrderInconsistency;
        return new Report(items.size(), failures, falseAccept, farUpper, successes, falseReject, inconsistent,
                orderUpper, abstain, calibrated, calibrated
                ? "calibrated on this reviewed set; still a proxy - not used for qualification in this release"
                : "NOT calibrated: judge output is a proxy and must not support any quality claim");
    }
}
