package dev.pointsman.gateway.exception;

import java.math.BigDecimal;

/**
 * HTTP 402 {@code budget_exhausted} — the S4 affordability/reserve ladder exhausted: no affordable
 * eligible model served, or a named model was unaffordable (REQ-S4-07, B-7). The honest "you'd be served
 * with more budget" terminal — a request that failed for MONEY, not availability, must present as 402,
 * never 503.
 *
 * <p>The handler enriches the body with {@code error.details.cheapest_price} + {@code remaining_balance}
 * (REQ-S4-07) via instanceof — the base-type mechanism, no named handler entry.
 */
public class BudgetExhaustedException extends GatewayException {

    private final BigDecimal cheapestPrice;   // nullable
    private final BigDecimal remainingBalance; // nullable

    private BudgetExhaustedException(String message, BigDecimal cheapestPrice, BigDecimal remainingBalance) {
        super(message, null, null, 402, "budget_exhausted", ErrorCodes.BUDGET_EXHAUSTED, null);
        this.cheapestPrice = cheapestPrice;
        this.remainingBalance = remainingBalance;
    }

    /** No affordable model served — the cheapest eligible price still exceeds the remaining balance. */
    public static BudgetExhaustedException of(BigDecimal cheapestPrice, BigDecimal remainingBalance) {
        String remain = remainingBalance == null ? "your remaining budget"
                : "$" + remainingBalance.toPlainString();
        String price = cheapestPrice == null ? "" : " (cheapest eligible model estimates $"
                + cheapestPrice.toPlainString() + ")";
        return new BudgetExhaustedException(
                "No affordable model fits " + remain + price
                        + ". Raise the budget or wait for the window to reset.",
                cheapestPrice, remainingBalance);
    }

    public BigDecimal cheapestPrice() {
        return cheapestPrice;
    }

    public BigDecimal remainingBalance() {
        return remainingBalance;
    }

    @Override
    public boolean isRetryable() {
        return false;   // a money stop, not a transient — the ladder never falls through it
    }
}
