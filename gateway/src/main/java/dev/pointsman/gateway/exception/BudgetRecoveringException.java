package dev.pointsman.gateway.exception;

/**
 * A spend cap applies to this request and its counter is not trusted: the counter store lost it, restarted, failed
 * over, or holds another generation, and the balance has not been re-established (budget recovery design 4.1, 4.6).
 *
 * <h2>503, never the budget's 402, and regardless of failure-mode</h2>
 * The caller is not over budget; the gateway cannot currently say how much was spent. Admitting would re-grant spend
 * the lost counter had already recorded, which is the defect this refusal exists to close, so
 * {@code pointsman.budget.failure-mode=allow} does not apply here (decision D4). A WARN cost rule is advisory and
 * never produces this; rolling request and token limits never do either (D5).
 *
 * <h2>Not ladder-retryable</h2>
 * The cap belongs to the identity, so every arm is equally fenced; the client should retry once recovery or an
 * operator attestation has restored trust.
 */
public class BudgetRecoveringException extends GatewayException {

    public BudgetRecoveringException(String reason) {
        super("Spend cannot be verified right now: the budget counter for this request is being recovered ("
                        + reason + "). Retry shortly.",
                null, null, 503, "service_unavailable", ErrorCodes.BUDGET_RECOVERING, null);
    }

    @Override
    public boolean isRetryable() {
        return false;   // the ladder must not hop; the client should retry
    }
}
