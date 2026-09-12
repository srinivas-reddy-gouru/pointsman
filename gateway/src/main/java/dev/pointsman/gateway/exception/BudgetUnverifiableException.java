package dev.pointsman.gateway.exception;

/**
 * The counter store is unavailable and an applicable spend cap could not be proved from the
 * durable ledger, under {@code pointsman.budget.failure-mode=deny} (September 2026 review, G10,
 * ruling R9).
 *
 * <h2>503, and why it is not the budget's 402</h2>
 * A 402 says the caller is over budget. This says nothing of the kind: it says the gateway cannot
 * currently tell, which is the gateway's problem and not the caller's. The review's own
 * developer-experience note asks that a 503 distinguish provider unavailability from an
 * unverifiable budget, so this carries its own error type and code rather than borrowing
 * {@link ProviderUnavailableException}'s.
 *
 * <h2>Not retryable, and that is not a contradiction</h2>
 * {@link #isRetryable()} is the ROUTER's question - should the fallback ladder try the next
 * provider - and the answer is no: a spend cap belongs to the identity, so every arm is equally
 * unprovable and hopping would burn the ladder to reach the same refusal. The CLIENT should
 * retry, which is what the 503 tells it. Two different questions that happen to share a word.
 */
public class BudgetUnverifiableException extends GatewayException {

    /** @deprecated the registry is {@link ErrorCodes#BUDGET_UNVERIFIABLE}; kept as the local alias. */
    public static final String CODE = ErrorCodes.BUDGET_UNVERIFIABLE;

    public BudgetUnverifiableException(int unprovableCaps) {
        super("Spend cannot be verified right now: the counter store is unavailable and "
                        + unprovableCaps + " applicable spend cap(s) cannot be read from the usage "
                        + "ledger. Refused rather than admitted because pointsman.budget.failure-mode "
                        + "is 'deny'. Retry shortly, or set it to 'allow' to admit unverifiable spend.",
                null, null, 503, "service_unavailable", ErrorCodes.BUDGET_UNVERIFIABLE, null);
    }

    @Override
    public boolean isRetryable() {
        return false;   // see the class javadoc: the ladder must not hop, the client should retry
    }
}
