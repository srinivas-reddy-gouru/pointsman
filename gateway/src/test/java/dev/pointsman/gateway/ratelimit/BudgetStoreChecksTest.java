package dev.pointsman.gateway.ratelimit;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The store checks' own freshness (review of the 15 September stores smoke). Their result used to stand for as long as
 * the process ran, so checks that stopped - a held scheduler thread, a wedged connection - left a PASS in place with
 * nothing saying it was old. It is now reported (health detail and a gauge) and deliberately NOT enforced: expiring a
 * PASS under {@code enforce} would turn a scheduler stall into a budget outage, refusing every budgeted request.
 */
class BudgetStoreChecksTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final AtomicLong now = new AtomicLong(1_000_000);

    private BudgetStoreChecks checks(String mode) {
        return new BudgetStoreChecks(null, mode, meters, 60_000, now::get);
    }

    @Test
    @DisplayName("a pass that stops being refreshed reads as stale in health and the gauge, and still admits")
    void aStalePassIsVisibleButKeepsAdmitting() {
        BudgetStoreChecks checks = checks("enforce");
        assertThat(checks.health().getDetails())
                .as("before any check has run there is nothing to trust yet")
                .containsEntry("stale", true)
                .containsEntry("lastCheckAgeMs", -1L);

        checks.publish(new BudgetStoreChecks.Result(true, List.of(), now.get()));
        assertThat(checks.health().getDetails()).containsEntry("stale", false).containsEntry("passing", true);
        assertThat(meters.get("pointsman.budget.store_checks_stale").gauge().value()).isZero();
        assertThat(checks.enforcing()).isFalse();

        now.addAndGet(180_001);   // three check intervals with no result
        assertThat(checks.health().getDetails()).containsEntry("stale", true);
        assertThat(meters.get("pointsman.budget.store_checks_stale").gauge().value()).isEqualTo(1.0);
        assertThat(checks.enforcing())
                .as("a stale pass keeps admitting: a scheduler stall must not become a budget outage")
                .isFalse();
    }

    @Test
    @DisplayName("a failing check still fences under enforce, and staleness is a separate signal")
    void aFailingCheckStillEnforces() {
        BudgetStoreChecks enforced = checks("enforce");
        enforced.publish(new BudgetStoreChecks.Result(false, List.of("maxmemory-policy is allkeys-lru, not noeviction"), now.get()));
        assertThat(enforced.enforcing()).isTrue();
        assertThat(enforced.health().getDetails()).containsEntry("stale", false).containsEntry("passing", false);
        assertThat(meters.get("pointsman.budget.store_checks_failing").gauge().value()).isEqualTo(1.0);

        BudgetStoreChecks reported = new BudgetStoreChecks(null, "report", new SimpleMeterRegistry(), 60_000, now::get);
        reported.publish(new BudgetStoreChecks.Result(false, List.of("same failure"), now.get()));
        assertThat(reported.enforcing()).as("report never fences").isFalse();
    }

    /**
     * AN EXCEPTION IS NOT PROOF OF DENIAL. {@code ACL DRYRUN} answers a denied command with an ordinary reply
     * ("This user has no permissions to run the ... command"), so a THROW means the check never ran - a lost
     * connection, a server error, an unsupported form. The catch here used to read the exception's message as
     * the answer, and since that message is not "OK", every inspection failure certified the very ACL it had
     * failed to inspect. The fence is complete only when the denials are READ, so unverified is a failure.
     */
    /** A counter store whose {@code ACL DRYRUN} answers every inspected command with {@code dryRunReply}. */
    private BudgetStoreChecks checksAnsweringDryRun(Object dryRunReply) {
        var server = org.mockito.Mockito.mock(
                org.springframework.data.redis.connection.RedisServerCommands.class);
        java.util.Properties policy = new java.util.Properties();
        policy.setProperty("maxmemory-policy", "noeviction");   // isolate the ACL half of the check
        org.mockito.Mockito.when(server.getConfig("maxmemory-policy")).thenReturn(policy);
        var connection = org.mockito.Mockito.mock(
                org.springframework.data.redis.connection.RedisConnection.class,
                (org.mockito.stubbing.Answer<Object>) invocation -> {
                    String method = invocation.getMethod().getName();
                    if ("serverCommands".equals(method)) {
                        return server;
                    }
                    if ("execute".equals(method)) {
                        Object[] all = invocation.getArguments();
                        byte[] first = all[1] instanceof byte[][] array ? array[0] : (byte[]) all[1];
                        if ("WHOAMI".equals(new String(first, java.nio.charset.StandardCharsets.UTF_8))) {
                            return "default".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        }
                        return dryRunReply;
                    }
                    return null;
                });
        var factory = org.mockito.Mockito.mock(
                org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory.class);
        org.mockito.Mockito.when(factory.getConnection()).thenReturn(connection);
        return new BudgetStoreChecks(factory, "enforce",
                new SimpleMeterRegistry(), 60_000, now::get);
    }

    @Test
    @DisplayName("a recognised denial passes: the fence is complete when the commands really are denied")
    void aRecognisedDenialPasses() {
        BudgetStoreChecks checks = checksAnsweringDryRun(
                "This user has no permissions to run the 'flushall' command"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        checks.check();
        assertThat(checks.enforcing()).as("every inspected command answered with a denial").isFalse();
        assertThat(checks.health().getDetails()).containsEntry("passing", true);
    }

    /**
     * THE THIRD OUTCOME. "OK" is permitted and a "no permissions" reply is denied; everything else was falling
     * through as denial - including a null reply, which {@code text()} renders as the string "null". That is the
     * exception branch's mistake in a different costume: the check passes having established nothing.
     */
    @Test
    @DisplayName("an unrecognised DRYRUN reply is unverifiable, not a denial - a null reply included")
    void anUnrecognisedReplyIsUnverifiable() {
        BudgetStoreChecks nullReply = checksAnsweringDryRun(null);
        nullReply.check();
        assertThat(nullReply.enforcing()).as("a reply that was never interpreted cannot close the fence").isTrue();
        assertThat(nullReply.health().getDetails().get("failures").toString())
                .contains("unrecognised ACL DRYRUN reply");

        BudgetStoreChecks garbage = checksAnsweringDryRun(
                "MOVED 3999 127.0.0.1:6381".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        garbage.check();
        assertThat(garbage.enforcing()).isTrue();
    }

    @Test
    @DisplayName("an ACL check that could not run is a FAILURE, never a proof that the command is denied")
    void anUnverifiableAclCheckIsAFailure() {
        var server = org.mockito.Mockito.mock(
                org.springframework.data.redis.connection.RedisServerCommands.class);
        java.util.Properties policy = new java.util.Properties();
        policy.setProperty("maxmemory-policy", "noeviction");   // the OTHER check passes, isolating this one
        org.mockito.Mockito.when(server.getConfig("maxmemory-policy")).thenReturn(policy);

        // A DEFAULT ANSWER rather than a stubbed varargs call. RedisConnection.execute is
        // execute(String, byte[]...), and a varargs matcher that fails to match does not error - it returns
        // Mockito's default null, text(null) reads "null", "null" is not "OK", so no failure is recorded and
        // the store CHECKS OUT CLEAN. The first version of this test did exactly that: it asserted nothing
        // and looked plausible doing it. Answering every call by method name cannot miss.
        var connection = org.mockito.Mockito.mock(
                org.springframework.data.redis.connection.RedisConnection.class,
                (org.mockito.stubbing.Answer<Object>) invocation -> {
                    String method = invocation.getMethod().getName();
                    if ("serverCommands".equals(method)) {
                        return server;
                    }
                    if ("execute".equals(method)) {
                        Object[] all = invocation.getArguments();
                        byte[] first = all[1] instanceof byte[][] array ? array[0] : (byte[]) all[1];
                        if ("WHOAMI".equals(new String(first, java.nio.charset.StandardCharsets.UTF_8))) {
                            return "default".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        }
                        throw new org.springframework.dao.QueryTimeoutException("ACL DRYRUN timed out");
                    }
                    return null;
                });
        var factory = org.mockito.Mockito.mock(
                org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory.class);
        org.mockito.Mockito.when(factory.getConnection()).thenReturn(connection);

        BudgetStoreChecks checks = new BudgetStoreChecks(factory, "enforce", meters, 60_000, now::get);
        checks.check();

        assertThat(checks.enforcing())
                .as("an inspection that never ran cannot certify the ACL it never inspected")
                .isTrue();
        assertThat(checks.health().getDetails().get("failures").toString())
                .contains("denial unverified");
    }
}
