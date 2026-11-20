package dev.pointsman.gateway.exception;

import java.sql.SQLException;
import java.util.Set;

/**
 * Whether a failure means the DATABASE IS UNAVAILABLE right now - it could not be reached, a
 * connection could not be obtained or was lost, the server is stopping, or a statement hit its
 * deadline - as opposed to a DEFECT (bad SQL, a constraint violation, a mapping error) that
 * retrying will not fix.
 *
 * <p>Only the first kind may become a retryable 503 or be skipped by an advisory read. Mapping every
 * database exception that way would disguise defects as outages; mapping none of them is how a
 * Hikari acquisition timeout on uncapped traffic reached clients as {@code 502 provider_error},
 * pool statistics included (dependency-outage drill, 2026-09-14).
 *
 * <p>The cause chain is walked because the same outage arrives wrapped differently by each layer:
 * Spring's translation ({@code CannotGetJdbcConnectionException}), a transaction that could not
 * begin, or a raw driver {@link SQLException} whose SQLState is the only reliable signal.
 *
 * <p><b>A SQLState is evidence; a wrapper type is a guess.</b> Any SQLState in the chain decides, and
 * a permanent one wins over every wrapper. The first version returned {@code true} for any
 * {@code CannotCreateTransactionException} before looking at its cause, so a transaction that could
 * not begin because of a wrong password ({@code 28P01}) or a syntax error ({@code 42601}) became a
 * retryable 503 (review, 2026-09-14). The same applies to a pool timeout: Hikari copies the last
 * connection failure's SQLState onto its timeout, so bad credentials arrive as a "transient"
 * connection exception carrying {@code 28P01}. Wrapper types count only when no SQLState exists.
 */
public final class DatabaseUnavailability {

    /** Beyond SQLState class 08 (connection exception): query_canceled (a statement_timeout),
     *  admin_shutdown, crash_shutdown, cannot_connect_now, too_many_connections. */
    private static final Set<String> UNAVAILABLE_STATES = Set.of("57014", "57P01", "57P02", "57P03", "53300");

    /** A cause chain deeper than this is treated as ending: guards against self-referential causes. */
    private static final int MAX_DEPTH = 32;

    private DatabaseUnavailability() { }

    public static boolean isUnavailable(Throwable failure) {
        boolean unavailableState = false;
        boolean unavailableType = false;
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_DEPTH; depth++) {
            if (current instanceof SQLException sql && sql.getSQLState() != null) {
                if (!isUnavailableState(sql.getSQLState())) {
                    return false;   // a known permanent error decides, whatever wraps it
                }
                unavailableState = true;
            }
            if (current instanceof org.springframework.dao.DataAccessResourceFailureException
                    || current instanceof org.springframework.dao.QueryTimeoutException
                    || current instanceof org.springframework.dao.TransientDataAccessResourceException
                    || current instanceof org.springframework.transaction.CannotCreateTransactionException
                    || current instanceof java.sql.SQLTransientConnectionException
                    || current instanceof java.sql.SQLTimeoutException
                    || current instanceof java.net.SocketTimeoutException) {
                unavailableType = true;
            }
            Throwable cause = current.getCause();
            current = cause == current ? null : cause;
        }
        return unavailableState || unavailableType;
    }

    private static boolean isUnavailableState(String sqlState) {
        return sqlState.startsWith("08") || UNAVAILABLE_STATES.contains(sqlState);
    }
}
