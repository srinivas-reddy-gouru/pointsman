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
 */
public final class DatabaseUnavailability {

    /** Beyond SQLState class 08 (connection exception): query_canceled (a statement_timeout),
     *  admin_shutdown, crash_shutdown, cannot_connect_now, too_many_connections. */
    private static final Set<String> UNAVAILABLE_STATES = Set.of("57014", "57P01", "57P02", "57P03", "53300");

    /** A cause chain deeper than this is treated as ending: guards against self-referential causes. */
    private static final int MAX_DEPTH = 32;

    private DatabaseUnavailability() { }

    public static boolean isUnavailable(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_DEPTH; depth++) {
            if (current instanceof org.springframework.dao.DataAccessResourceFailureException
                    || current instanceof org.springframework.dao.QueryTimeoutException
                    || current instanceof org.springframework.dao.TransientDataAccessResourceException
                    || current instanceof org.springframework.transaction.CannotCreateTransactionException
                    || current instanceof java.sql.SQLTransientConnectionException
                    || current instanceof java.sql.SQLTimeoutException
                    || current instanceof java.net.SocketTimeoutException) {
                return true;
            }
            if (current instanceof SQLException sql && sql.getSQLState() != null
                    && (sql.getSQLState().startsWith("08") || UNAVAILABLE_STATES.contains(sql.getSQLState()))) {
                return true;
            }
            Throwable cause = current.getCause();
            current = cause == current ? null : cause;
        }
        return false;
    }
}
