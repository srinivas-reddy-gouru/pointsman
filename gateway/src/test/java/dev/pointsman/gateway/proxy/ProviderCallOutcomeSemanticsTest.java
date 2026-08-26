package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.exception.ProviderUnavailableException;
import dev.pointsman.gateway.exception.RateLimitException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The reward posture of the outcome taxonomy, pinned in one place: WHICH failures teach the
 * bandit the arm is bad. The line is capacity/policy versus the arm's own health - a fact about
 * whether anyone could serve is never evidence about how well this arm serves.
 *
 * <p>The 429 case is the one this class exists for: a provider rate limit produced NO answer,
 * not a bad one - the vendor said not right now. Penalizing it fed the hard-failure floor (0.0),
 * and the Agrawal-Goyal binarization makes that DETERMINISTIC rather than noisy: Bernoulli(0.0)
 * always draws zero, so every 429 was a reliable beta += 1 on an arm whose answers were never
 * wrong. Eligibility during a limited window is already handled quality-blind - the 5s
 * per-deployment cooldown blocks immediate re-selection and sustained 429s open the provider
 * breaker (self-healing) - so exempting the penalty loses nothing on the availability axis.
 */
class ProviderCallOutcomeSemanticsTest {

    @Test
    @DisplayName("a provider 429 never penalizes the arm: no capacity is not bad quality")
    void rateLimitedDoesNotPenalizeTheArm() {
        ProviderCallOutcome outcome = new ProviderCallOutcome.RateLimited(
                new RateLimitException("kimi", "kimi-k2.6", null));

        assertThat(outcome.penalizesArm())
                .as("the same fact - no capacity - one hop away from BudgetReserved in the same "
                        + "enum, whose own javadoc rules it: policy/contention is not the arm's "
                        + "quality")
                .isFalse();
        assertThat(outcome.advancesLadder()).isTrue();       // the request still gets served
        assertThat(outcome.cooldownsProvider())
                .as("eligibility stays quality-blind: the cooldown still fires")
                .isTrue();
    }

    @Test
    @DisplayName("the exemption set, complete: caller error, budget race, model rule, rate limit")
    void theExemptionSetIsCapacityAndPolicyNotHealth() {
        assertThat(new ProviderCallOutcome.NonRetryableCallerError(
                new dev.pointsman.gateway.exception.InvalidRequestException("p", "m", null))
                .penalizesArm()).isFalse();
        assertThat(new ProviderCallOutcome.BudgetReserved("m").penalizesArm()).isFalse();
        assertThat(new ProviderCallOutcome.ModelRuleLimited("m", "rpm:scope", 0)
                .penalizesArm()).isFalse();
    }

    @Test
    @DisplayName("the arm's own health still penalizes: transient faults and 5xx")
    void healthFailuresStillPenalize() {
        assertThat(new ProviderCallOutcome.Transient(
                new dev.pointsman.gateway.exception.ProviderTimeoutException("p", "m", null))
                .penalizesArm())
                .as("a timeout IS the arm failing to serve - the signal R3 exists for")
                .isTrue();
        assertThat(new ProviderCallOutcome.UpstreamServerError(
                new ProviderUnavailableException("p", "m", null), false)
                .penalizesArm())
                .as("a 5xx IS the arm's own health")
                .isTrue();
    }
}
