package io.illg.gateway.security;

import io.illg.gateway.routing.bandit.RewardReporter;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * NEW-1 (Phase 0 find) — RED-FIRST proof, OPERATOR-GATED. Targeted reward poisoning: the feedback path
 * applies a reward for a {@code decisionId} with <b>no check the id belongs to the submitting key</b>, and
 * all anonymous callers share one {@code ANON_KEY_ID} bucket — so any anon caller can down-vote another's
 * decisions and poison the bandit. The learning-axis twin of C-1.
 *
 * <p>Structural proof: {@link RewardReporter#reportFeedback} takes only {@code (decisionId, score)} — there
 * is no submitter identity in its signature, so ownership cannot be verified. This test asserts the SAFE
 * design (a submitter parameter exists) and therefore <b>fails against today's code</b>.
 *
 * <p><b>@Disabled per the 2a ruling (five-axis-plan.md): STOP for the operator's ruling before any fix.</b>
 * Options: (a) verify decision-id↔key ownership before applying reward; (b) salt the anon feedback identity
 * so anon callers can't reach each other's decisions; (c) accept + document. Enable + invert after the ruling.
 */
@Tag("security-guard")
@Disabled("NEW-1 operator-gated: RED against current code (reportFeedback has no submitter identity). "
        + "Enable after the ruling among verify-ownership / salt-anon / accept-and-document.")
class AnonRewardPoisoningRedFirstTest {

    @Test
    void reportFeedbackCanVerifyOwnership_hasASubmitterIdentityParameter() {
        boolean hasSubmitterParam = Arrays.stream(RewardReporter.class.getMethods())
                .filter(m -> m.getName().equals("reportFeedback"))
                .flatMap(m -> Arrays.stream(m.getParameterTypes()))
                .anyMatch(t -> t.getSimpleName().toLowerCase().contains("uuid")   // a key/tenant id
                        || t.getSimpleName().toLowerCase().contains("identity")
                        || t.getSimpleName().toLowerCase().contains("bundle"));
        assertThat(hasSubmitterParam)
                .as("NEW-1: reportFeedback must carry the submitter identity to verify decision-id ownership")
                .isTrue();   // RED today: the method is reportFeedback(String decisionId, double score)
    }
}
