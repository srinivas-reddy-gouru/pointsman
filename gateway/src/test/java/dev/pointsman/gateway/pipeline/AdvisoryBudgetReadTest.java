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

    private static final dev.pointsman.gateway.ratelimit.RuleCostVerdict UNSPOKEN =
            dev.pointsman.gateway.ratelimit.RuleCostVerdict.UNSPOKEN;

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
    @DisplayName("counter store errored under deny: the advisory ledger read is skipped entirely")
    void denyOutageNeverReadsTheLedger() {
        assertThat(RequestAdmission.advisoryBalance(UNSPOKEN, true,
                dev.pointsman.gateway.ratelimit.BudgetFailureMode.DENY,
                new java.util.concurrent.Semaphore(4), oracle, null, null, meters)).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(oracle);
        assertThat(meters.counter(RequestAdmission.ADVISORY_READ_SKIPPED, "reason", "deny").count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("counter store errored under allow: the advisory read never waits for a permit, and returns it")
    void allowOutageReadIsBounded() {
        java.util.concurrent.Semaphore none = new java.util.concurrent.Semaphore(0);
        assertThat(RequestAdmission.advisoryBalance(UNSPOKEN, true,
                dev.pointsman.gateway.ratelimit.BudgetFailureMode.ALLOW,
                none, oracle, null, null, meters)).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(oracle);

        when(oracle.tightestRemaining(any(), any())).thenReturn(Optional.of(new BigDecimal("1.50")));
        java.util.concurrent.Semaphore one = new java.util.concurrent.Semaphore(1);
        assertThat(RequestAdmission.advisoryBalance(UNSPOKEN, true,
                dev.pointsman.gateway.ratelimit.BudgetFailureMode.ALLOW,
                one, oracle, null, null, meters)).contains(new BigDecimal("1.50"));
        assertThat(one.availablePermits()).as("the permit is returned").isEqualTo(1);
    }

    /**
     * THE FENCED PATH, which is the one that escaped the September review: the store ANSWERED, so
     * {@code storeErrored} is false and the deny guard above never sees it, while the request is already
     * refusing 503 budget_recovering. It read month-long spend sums to decorate a body nobody receives, for
     * the whole window between a counter recovering and its store checks passing - 20 connections held
     * against a five-million-row ledger, until identity resolution itself could not get one and BOTH
     * gateways refused all traffic, capped and uncapped, at the auth filter (fault runs, 16 September).
     */
    @Test
    @DisplayName("a fenced request reads no ledger: it is already refusing, and no historical sum can change that")
    void fencedNeverReadsTheLedger() {
        assertThat(RequestAdmission.advisoryBalance(
                dev.pointsman.gateway.ratelimit.RuleCostVerdict.FENCED, false,
                dev.pointsman.gateway.ratelimit.BudgetFailureMode.ALLOW,
                new java.util.concurrent.Semaphore(4), oracle, null, null, meters)).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(oracle);
        assertThat(meters.counter(RequestAdmission.ADVISORY_READ_SKIPPED, "reason", "refusing").count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("a refused request reads no ledger either: the reservation already ran out")
    void refusedNeverReadsTheLedger() {
        assertThat(RequestAdmission.advisoryBalance(
                dev.pointsman.gateway.ratelimit.RuleCostVerdict.REFUSE, false,
                dev.pointsman.gateway.ratelimit.BudgetFailureMode.ALLOW,
                new java.util.concurrent.Semaphore(4), oracle, null, null, meters)).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(oracle);
    }

    /**
     * THE UNRECORDED PATH (fast-refusal v5, stage 149 of 10 November 2026). The manifest's PREPARE had already waited
     * 2,000 ms for the connection pool and failed; the verdict was UNRECORDED, which the budget gate refuses 503 before
     * any dispatch. The advisory read then waited for the SAME pool a second time: three refusals at 4.0 s.
     */
    @Test
    @DisplayName("an unrecorded request reads no ledger: its refusal is decided, and the permit stays free")
    void unrecordedNeverReadsTheLedger() {
        java.util.concurrent.Semaphore four = new java.util.concurrent.Semaphore(4);
        assertThat(RequestAdmission.advisoryBalance(
                dev.pointsman.gateway.ratelimit.RuleCostVerdict.UNRECORDED, false,
                dev.pointsman.gateway.ratelimit.BudgetFailureMode.ALLOW,
                four, oracle, null, null, meters)).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(oracle);
        assertThat(four.availablePermits()).as("no permit was taken").isEqualTo(4);
        assertThat(meters.counter(RequestAdmission.ADVISORY_READ_SKIPPED, "reason", "unrecorded").count())
                .isEqualTo(1.0);
        assertThat(meters.counter(RequestAdmission.ADVISORY_READ_SKIPPED, "reason", "refusing").count())
                .as("counted apart from fenced and refused").isZero();
    }

    @Test
    @DisplayName("the double pool timeout: an exhausted pool is not waited for a second time after the manifest failed")
    void unrecordedDoesNotWaitForAnExhaustedPoolAgain() {
        when(oracle.tightestRemaining(any(), any())).thenThrow(
                new org.springframework.jdbc.CannotGetJdbcConnectionException("Failed to obtain JDBC Connection",
                        new java.sql.SQLTransientConnectionException(
                                "HikariPool-1 - Connection is not available, request timed out after 2000ms")));

        for (var mode : dev.pointsman.gateway.ratelimit.BudgetFailureMode.values()) {
            for (boolean storeErrored : new boolean[] {false, true}) {
                assertThat(RequestAdmission.advisoryBalance(
                        dev.pointsman.gateway.ratelimit.RuleCostVerdict.UNRECORDED, storeErrored, mode,
                        new java.util.concurrent.Semaphore(4), oracle, null, null, meters)).isEmpty();
            }
        }
        org.mockito.Mockito.verifyNoInteractions(oracle);
        assertThat(failures()).as("no second pool timeout was taken").isZero();
        assertThat(meters.counter(RequestAdmission.ADVISORY_READ_SKIPPED, "reason", "unrecorded").count())
                .as("every mode and store state skips under the one reason").isEqualTo(4.0);
    }

    /**
     * The HEALTHY path is bounded too, and that is not belt-and-braces: the pool exhaustion in the fault runs
     * began during WARMUP, minutes before any fault was injected, while capped counters were still
     * initialising and every such request fell through to an unbounded sum.
     */
    @Test
    @DisplayName("the healthy advisory read takes a permit as well - an outage is not the only way to flood the pool")
    void healthyReadIsBoundedToo() {
        java.util.concurrent.Semaphore none = new java.util.concurrent.Semaphore(0);
        assertThat(RequestAdmission.advisoryBalance(UNSPOKEN, false,
                dev.pointsman.gateway.ratelimit.BudgetFailureMode.DENY,
                none, oracle, null, null, meters)).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(oracle);
        assertThat(meters.counter(RequestAdmission.ADVISORY_READ_SKIPPED, "reason", "bounded").count())
                .isEqualTo(1.0);

        when(oracle.tightestRemaining(any(), any())).thenReturn(Optional.of(new BigDecimal("2.75")));
        java.util.concurrent.Semaphore one = new java.util.concurrent.Semaphore(1);
        assertThat(RequestAdmission.advisoryBalance(UNSPOKEN, false,
                dev.pointsman.gateway.ratelimit.BudgetFailureMode.DENY,
                one, oracle, null, null, meters)).contains(new BigDecimal("2.75"));
        assertThat(one.availablePermits()).as("the permit is returned").isEqualTo(1);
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
