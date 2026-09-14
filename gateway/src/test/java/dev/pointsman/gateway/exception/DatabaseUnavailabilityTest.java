package dev.pointsman.gateway.exception;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The line between "the database is unavailable" (a retryable outage) and "something is wrong"
 * (a defect). Each positive case is a shape the dependency-outage drill produced on 2026-09-14;
 * each negative case is a defect that must never be disguised as a retryable 503.
 */
class DatabaseUnavailabilityTest {

    @Test
    @DisplayName("a pool acquisition timeout is unavailability (the drill's 502 provider_error)")
    void poolAcquisitionTimeout() {
        assertThat(DatabaseUnavailability.isUnavailable(
                new org.springframework.jdbc.CannotGetJdbcConnectionException("Failed to obtain JDBC Connection",
                        new SQLTransientConnectionException("HikariPool-1 - Connection is not available")))).isTrue();
        assertThat(DatabaseUnavailability.isUnavailable(
                new org.springframework.dao.DataAccessResourceFailureException("Unable to acquire JDBC Connection"))).isTrue();
    }

    @Test
    @DisplayName("a lost or refused connection is unavailability by SQLState class 08, however it is wrapped")
    void connectionExceptionStates() {
        for (String state : new String[]{"08001", "08003", "08006"}) {
            var wrapped = new org.springframework.orm.jpa.JpaSystemException(
                    new RuntimeException("wrapper", new SQLException("This connection has been closed.", state)));
            assertThat(DatabaseUnavailability.isUnavailable(wrapped)).as(state).isTrue();
        }
    }

    @Test
    @DisplayName("a statement timeout, a stopping server and connection exhaustion are unavailability")
    void serverSideUnavailabilityStates() {
        for (String state : new String[]{"57014", "57P01", "57P02", "57P03", "53300"}) {
            assertThat(DatabaseUnavailability.isUnavailable(new org.springframework.jdbc.UncategorizedSQLException(
                    "query", "select 1", new SQLException("server said no", state)))).as(state).isTrue();
        }
        assertThat(DatabaseUnavailability.isUnavailable(
                new org.springframework.dao.QueryTimeoutException("statement timed out"))).isTrue();
        assertThat(DatabaseUnavailability.isUnavailable(new java.net.SocketTimeoutException("Read timed out"))).isTrue();
    }

    @Test
    @DisplayName("a transaction that cannot begin is unavailability")
    void transactionCannotBegin() {
        assertThat(DatabaseUnavailability.isUnavailable(
                new org.springframework.transaction.CannotCreateTransactionException("Could not open JPA EntityManager"))).isTrue();
    }

    @Test
    @DisplayName("defects are never unavailability: bad SQL, a constraint, a mapping error, a plain bug")
    void defectsAreNotUnavailability() {
        assertThat(DatabaseUnavailability.isUnavailable(new org.springframework.jdbc.BadSqlGrammarException(
                "load", "select nope", new SQLException("syntax error", "42601")))).isFalse();
        assertThat(DatabaseUnavailability.isUnavailable(new org.springframework.dao.DataIntegrityViolationException(
                "duplicate", new SQLException("unique violation", "23505")))).isFalse();
        assertThat(DatabaseUnavailability.isUnavailable(new IllegalStateException("bug"))).isFalse();
        assertThat(DatabaseUnavailability.isUnavailable(new SQLException("no state"))).isFalse();
        assertThat(DatabaseUnavailability.isUnavailable(null)).isFalse();
    }

    @Test
    @DisplayName("a self-referential cause chain terminates")
    void selfReferentialCauseTerminates() {
        var loop = new RuntimeException("loop") {
            @Override
            public synchronized Throwable getCause() {
                return new RuntimeException("again", this);
            }
        };
        assertThat(DatabaseUnavailability.isUnavailable(loop)).isFalse();
    }
}
