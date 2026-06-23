package io.illg.gateway.tenancy;

import java.math.BigDecimal;
import java.util.Collection;

/**
 * Returns the USD spent in a {@link SpendScope}'s current window — the fast read that budget checks use
 * instead of querying the ledger on every request.
 *
 * <p>The append-only {@code usage_events} ledger is the authoritative source of truth. The default
 * {@link LedgerSpendCounter} reads it directly on every check — exact, no overshoot, one query per
 * check. The {@link RedisSpendCounter} slots in behind this interface to make it fast <em>and</em>
 * exact: a shared, near-real-time atomic counter (incremented per request, window-keyed), correct
 * across instances — the same swap pattern as the rate limiters. A read-through cache is deliberately
 * avoided, as its staleness window would admit over-budget traffic under load.
 */
public interface SpendCounter {

    /** Total USD spent in {@code scope} since its {@code windowStart} (never {@code null}; {@code 0} when none). */
    BigDecimal spent(SpendScope scope);

    /**
     * Adds {@code cost} to the live counter for each scope — called once per billable request, just
     * before the usage row is persisted, so a counter stays current without re-reading the ledger.
     *
     * <p>No-op by default: ledger-direct implementations derive spend from the database on every read
     * and keep no counter to advance. Only a counting backend (Redis) overrides this.
     */
    default void record(Collection<SpendScope> scopes, BigDecimal cost) {
        // ledger-direct counters keep no running total to advance
    }
}
