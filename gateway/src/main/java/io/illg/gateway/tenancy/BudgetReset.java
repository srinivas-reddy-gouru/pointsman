package io.illg.gateway.tenancy;

/**
 * How often a {@link VirtualKey}'s budget window restarts. The budget is enforced against the spend
 * accumulated since the start of the current window (UTC).
 */
public enum BudgetReset {
    /** Window starts at 00:00 UTC today. */
    DAILY,
    /** Window starts at 00:00 UTC on Monday of the current ISO week. */
    WEEKLY,
    /** Window starts at 00:00 UTC on the first day of the current month (the default). */
    MONTHLY
}
