package dev.pointsman.gateway.tenancy;

/**
 * How often a budget window restarts, carried on the identity entities' {@code budget_window} columns and
 * the anonymous {@code default-key} config. NOTE: the v0.1 engine enforces every budget over one global
 * tumbling window and does not yet honour per-scope values — they are persisted as the landing pad for the
 * calendar-aligned per-scope windows in docs/ROADMAP.md (v0.2).
 */
public enum BudgetReset {
    /** Window starts at 00:00 UTC today. */
    DAILY,
    /** Window starts at 00:00 UTC on Monday of the current ISO week. */
    WEEKLY,
    /** Window starts at 00:00 UTC on the first day of the current month (the default). */
    MONTHLY
}
