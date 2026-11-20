package dev.pointsman.gateway.redis;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.dao.QueryTimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The counter store's breaker. Three properties, each of which would be a defect if absent.
 */
class RedisBreakerTest {

    private static QueryTimeoutException hanging() {
        return new QueryTimeoutException("Redis command timed out");
    }

    /**
     * M-BREAKER-OPENS: a hanging Redis stops costing every request its command budget.
     *
     * <p>Without this the timeout decides how long each attempt wastes and nothing decides whether
     * to attempt. At N instances every request pays the budget, forever, and those attempts are
     * themselves load on a server already struggling.
     */
    @Test
    @DisplayName("M-BREAKER-OPENS: five consecutive health failures stop the calls")
    void opensAfterConsecutiveHealthFailures() {
        RedisBreaker breaker = new RedisBreaker();
        for (int i = 0; i < RedisBreaker.FAILURE_THRESHOLD; i++) {
            assertThatThrownBy(() -> breaker.call("op", () -> {
                throw hanging();
            })).isInstanceOf(QueryTimeoutException.class);
        }
        assertThat(breaker.state()).isEqualTo("open");

        // The sixth call never reaches Redis at all - that is the whole point.
        assertThatThrownBy(() -> breaker.call("op", () -> "should not run"))
                .isInstanceOf(RedisBreaker.RedisBreakerOpenException.class)
                .hasMessageContaining("skipping op");
    }

    /**
     * M-BREAKER-IGNORES-DATA-ERRORS: one malformed call must not trip the circuit for everybody.
     *
     * <p>A connection refused says something about Redis. A script returning an unexpected shape
     * says something about the request that made it. Counting the second kind would let one caller
     * take the store away from all of them - the distinction is the sharpest thing in LiteLLM's
     * implementation and it is copied deliberately.
     */
    @Test
    @DisplayName("M-BREAKER-IGNORES-DATA-ERRORS: a request problem never opens the circuit")
    void dataErrorsDoNotOpenIt() {
        RedisBreaker breaker = new RedisBreaker();
        for (int i = 0; i < RedisBreaker.FAILURE_THRESHOLD * 3; i++) {
            assertThatThrownBy(() -> breaker.call("op", () -> {
                throw new InvalidDataAccessApiUsageException("bad argument shape");
            })).isInstanceOf(InvalidDataAccessApiUsageException.class);
        }
        assertThat(breaker.state()).as("a request problem is not the store's health").isEqualTo("closed");
        assertThat(breaker.isClosed()).isTrue();
    }

    /**
     * M-BREAKER-THROWS-RUNTIME: the open circuit lands in the callers' existing catch blocks.
     *
     * <p>This is the property the fail-open/fail-closed asymmetry rests on.
     * {@code LimitRuleEngine.attempt} catches {@code Throwable} and sets {@code storeErrored},
     * which routes budgets to the durable ledger while rates fail open. A breaker that returned a
     * sentinel instead would need every caller to handle it correctly, and one that forgot would
     * silently convert a fail-closed money control into a fail-open one.
     */
    @Test
    @DisplayName("M-BREAKER-THROWS-RUNTIME: an open circuit is a RuntimeException, not a sentinel")
    void openCircuitThrowsRuntimeSoExistingCatchesHandleIt() {
        RedisBreaker breaker = new RedisBreaker();
        for (int i = 0; i < RedisBreaker.FAILURE_THRESHOLD; i++) {
            assertThatThrownBy(() -> breaker.call("op", () -> {
                throw new DataAccessResourceFailureException("connection refused");
            })).isInstanceOf(DataAccessResourceFailureException.class);
        }
        assertThat(RedisBreaker.RedisBreakerOpenException.class)
                .as("must be unchecked so LimitRuleEngine's catch(Throwable) takes its degraded path")
                .matches(RuntimeException.class::isAssignableFrom);

        boolean reachedTheExistingDegradedBranch = false;
        try {
            breaker.call("op", () -> "unreachable");
        } catch (Throwable t) {           // exactly what LimitRuleEngine.attempt does
            reachedTheExistingDegradedBranch = true;
        }
        assertThat(reachedTheExistingDegradedBranch).isTrue();
    }
}
