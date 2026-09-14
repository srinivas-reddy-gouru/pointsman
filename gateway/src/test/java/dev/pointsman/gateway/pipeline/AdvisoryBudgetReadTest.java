package dev.pointsman.gateway.pipeline;

import dev.pointsman.gateway.ratelimit.BudgetOracle;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The advisory budget read on requests that reserved no cost counter. The dependency-outage drill
 * (2026-09-14) found it unguarded: with PostgreSQL unavailable, uncapped traffic received
 * {@code 502 provider_error} from a best-effort read that decides nothing.
 */
class AdvisoryBudgetReadTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final BudgetOracle oracle = mock(BudgetOracle.class);

    private double failures() {
        var counter = meters.find(RequestAdmission.ADVISORY_READ_FAILURES).counter();
        return counter == null ? 0.0 : counter.count();
    }

    @Test
    @DisplayName("an unavailable database means no advisory balance, counted - never a provider error")
    void unavailableDatabaseIsNoAdvisoryBalance() {
        when(oracle.tightestRemaining(any(), any())).thenThrow(
                new org.springframework.jdbc.CannotGetJdbcConnectionException("Failed to obtain JDBC Connection",
                        new java.sql.SQLTransientConnectionException("HikariPool-1 - Connection is not available")));

        assertThat(RequestAdmission.advisoryTightestRemaining(oracle, null, null, meters)).isEmpty();
        assertThat(failures()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("a database defect still propagates: skipping it would hide a bug behind an advisory read")
    void defectPropagates() {
        var defect = new org.springframework.jdbc.BadSqlGrammarException("load rules", "select nope",
                new java.sql.SQLException("syntax error", "42601"));
        when(oracle.tightestRemaining(any(), any())).thenThrow(defect);

        assertThatThrownBy(() -> RequestAdmission.advisoryTightestRemaining(oracle, null, null, meters))
                .isSameAs(defect);
        assertThat(failures()).isZero();
    }

    @Test
    @DisplayName("a readable balance passes through unchanged, and no oracle means no balance")
    void healthyReadAndAbsentOracle() {
        when(oracle.tightestRemaining(any(), any())).thenReturn(Optional.of(new BigDecimal("4.25")));

        assertThat(RequestAdmission.advisoryTightestRemaining(oracle, null, null, meters))
                .contains(new BigDecimal("4.25"));
        assertThat(RequestAdmission.advisoryTightestRemaining(null, null, null, meters)).isEmpty();
        assertThat(failures()).isZero();
    }
}
