package dev.pointsman.gateway.proxy;

import dev.pointsman.gateway.exception.ProviderUnavailableException;
import dev.pointsman.gateway.exception.RateLimitException;
import dev.pointsman.gateway.exception.strategy.GenericExceptionStrategy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;

import java.nio.charset.StandardCharsets;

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
    @DisplayName("a provider 402 Insufficient Balance never penalizes the arm: an empty wallet is not a bad model")
    void billingExhaustedDoesNotPenalizeTheArm() {
        // The same ruling one wire shape further out: OpenAI's exhausted quota rides HTTP 429 and
        // inherits the RateLimited exemption by accident; DeepSeek's rides HTTP 402 "Insufficient
        // Balance" and fell through the status map to BadGateway -> UpstreamServerError, teaching
        // the bandit the model is poor and opening the breaker over the OPERATOR's account state.
        // Driven through the real strategy pipeline, exactly as the wire delivers it.
        var raw = HttpClientErrorException.create(HttpStatus.PAYMENT_REQUIRED, "Payment Required",
                HttpHeaders.EMPTY,
                "{\"error\":{\"message\":\"Insufficient Balance\",\"type\":\"unknown_error\"}}"
                        .getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
        ProviderCallOutcome outcome = ProviderCallOutcome.classify(
                new GenericExceptionStrategy().map("deepseek", "deepseek-chat", raw),
                "deepseek", "deepseek-chat");

        assertThat(outcome.penalizesArm())
                .as("an exhausted account balance is the purest capacity fact of the exemptions - "
                        + "and it is a fact about the ACCOUNT, not the model, so learning anything "
                        + "about the arm from it is doubly wrong")
                .isFalse();
        assertThat(outcome.advancesLadder()).as("siblings still serve the request").isTrue();
        assertThat(outcome.cooldownsProvider())
                .as("cooldown-style eligibility, not breaker-feeding: probes resume on the "
                        + "cooldown clock and heal the moment the account is topped up")
                .isTrue();
    }

    @Test
    @DisplayName("the OpenAI wire shape of the same condition: 429 insufficient_quota is billing, not rate limit")
    void insufficientQuotaOn429IsBillingNotRateLimit() {
        // Two vendors, same condition, previously opposite treatment. The 429 shape was already
        // non-penalizing by inheriting RateLimited; classifying it as billing keeps that posture
        // AND adds what a rate limit never needs - the operator-action ERROR (a rate limit
        // resolves itself; an empty account does not).
        var raw = HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS, "Too Many Requests",
                HttpHeaders.EMPTY,
                "{\"error\":{\"message\":\"You exceeded your current quota\",\"code\":\"insufficient_quota\"}}"
                        .getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
        ProviderCallOutcome outcome = ProviderCallOutcome.classify(
                new GenericExceptionStrategy().map("openai", "gpt-4o-mini", raw),
                "openai", "gpt-4o-mini");

        assertThat(outcome).isInstanceOf(ProviderCallOutcome.ProviderBillingExhausted.class);
        assertThat(outcome.penalizesArm()).isFalse();
        assertThat(outcome.cooldownsProvider()).isTrue();
    }

    @Test
    @DisplayName("RULED: context-length exceeded KEEPS the penalty - window-vs-workload fit is the arm's own")
    void contextLengthExceededKeepsThePenaltyByRuling() {
        // Ruled deliberately, not left inconsistent by accident: unlike a wallet, a rate limit,
        // or a budget race, a too-small window is a DURABLE fact about this model against this
        // tenant's traffic - exactly the model-vs-workload fit the sampler exists to learn. The
        // ascending-window chain serves the immediate request; the penalty steers future picks.
        // And the condition only reaches the ladder when the registry omits the window (a
        // declared window refuses pre-flight at zero cost), so the penalty is confined to the
        // undeclared-window state whose real fix is declaring it.
        ProviderCallOutcome outcome = new ProviderCallOutcome.ContextLengthExceeded(
                new dev.pointsman.gateway.exception.ContextWindowExceededException(
                        "deepseek", "deepseek-chat", null));

        assertThat(outcome.penalizesArm()).isTrue();
        assertThat(outcome.advancesLadder()).as("the window-ascending chain still serves").isTrue();
    }

    @Test
    @DisplayName("the exemption set, complete: caller error, budget race, model rule, rate limit, billing")
    void theExemptionSetIsCapacityAndPolicyNotHealth() {
        assertThat(new ProviderCallOutcome.NonRetryableCallerError(
                new dev.pointsman.gateway.exception.InvalidRequestException("p", "m", null))
                .penalizesArm()).isFalse();
        assertThat(new ProviderCallOutcome.BudgetReserved("m").penalizesArm()).isFalse();
        assertThat(new ProviderCallOutcome.ModelRuleLimited("m", "rpm:scope", 0)
                .penalizesArm()).isFalse();
        assertThat(new ProviderCallOutcome.ProviderBillingExhausted(
                new dev.pointsman.gateway.exception.ProviderBillingException("p", "m", null))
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
