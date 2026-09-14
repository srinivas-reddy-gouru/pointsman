package dev.pointsman.gateway.ratelimit;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;

/**
 * THE STORE CHECKS the budget fence relies on (budget recovery design 4.1): the run_id check catches every restart,
 * failover and reload, but two things change counters without a new process lifetime - an in-process data
 * command (RESTORE, SWAPDB, FLUSHALL, FLUSHDB, DEBUG, CONFIG SET dir/dbfilename) and eviction. The fence is complete
 * only when the gateway's Redis user is denied the first and the server runs {@code maxmemory-policy noeviction}.
 *
 * <h2>Report by default (decided 14 September 2026)</h2>
 * The shipped Compose runs one Redis, shared with the cache, with no ACL user, so both checks fail on a default
 * install. {@code pointsman.budget.fence.store-checks=report} (the default) says so - health detail, the
 * {@code pointsman.budget.store_checks_failing} gauge, a WARN once per state change - and keeps budgets open.
 * {@code enforce} fences every budgeted tag while a check fails ({@link #enforcing()} is read by the trust store).
 *
 * <h2>How each check is made without executing anything</h2>
 * {@code ACL DRYRUN <user> <command> ...} answers whether this user may run a command; "OK" means permitted, which
 * fails the check. {@code ACL WHOAMI} names the user. {@code CONFIG GET maxmemory-policy} reads the policy; when the
 * user may not read config, the result is "unknown" and fails the check (unproven is not proven).
 */
@Component
public class BudgetStoreChecks implements HealthIndicator {

    private static final Logger log = LoggerFactory.getLogger(BudgetStoreChecks.class);

    /** Commands the fence requires denied, each with representative arguments for DRYRUN. */
    static final List<List<String>> MUST_BE_DENIED = List.of(
            List.of("RESTORE", "{fence-probe}:k", "0", "x"),
            List.of("SWAPDB", "0", "1"),
            List.of("FLUSHALL"),
            List.of("FLUSHDB"),
            List.of("DEBUG", "RELOAD"),
            List.of("CONFIG", "SET", "dir", "/tmp"));

    public enum Mode { REPORT, ENFORCE }

    record Result(boolean passing, List<String> failures) { }

    private final LettuceConnectionFactory counterFactory;
    private final Mode mode;
    private final AtomicReference<Result> last = new AtomicReference<>(new Result(true, List.of()));

    public BudgetStoreChecks(@Nullable @Qualifier("counterConnectionFactory") LettuceConnectionFactory counterFactory,
                             @Value("${pointsman.budget.fence.store-checks:report}") String mode,
                             MeterRegistry meters) {
        this.counterFactory = counterFactory;
        this.mode = Mode.valueOf(mode.trim().toUpperCase(java.util.Locale.ROOT));
        Gauge.builder("pointsman.budget.store_checks_failing", last, r -> r.get().passing() ? 0 : 1)
                .description("1 while the budget fence's store checks (ACL denials, noeviction) fail").register(meters);
    }

    /** Whether a failing check fences budgets now. */
    public boolean enforcing() {
        return mode == Mode.ENFORCE && !last.get().passing();
    }

    @Scheduled(initialDelayString = "0", fixedDelayString = "${pointsman.budget.fence.store-check-ms:60000}")
    public void check() {
        if (counterFactory == null) {
            return;
        }
        List<String> failures = new ArrayList<>();
        try (RedisConnection connection = counterFactory.getConnection()) {
            Properties policy = connection.serverCommands().getConfig("maxmemory-policy");
            String value = policy == null ? null : policy.getProperty("maxmemory-policy");
            if (!"noeviction".equals(value)) {
                failures.add("maxmemory-policy is " + (value == null ? "unreadable" : value) + ", not noeviction");
            }
        } catch (RuntimeException e) {
            failures.add("maxmemory-policy unreadable: " + e.getClass().getSimpleName());
        }
        try (RedisConnection connection = counterFactory.getConnection()) {
            String user = text(connection.execute("ACL", bytes("WHOAMI")));
            for (List<String> command : MUST_BE_DENIED) {
                List<byte[]> args = new ArrayList<>();
                args.add(bytes("DRYRUN"));
                args.add(bytes(user));
                command.forEach(part -> args.add(bytes(part)));
                String answer;
                try {
                    answer = text(connection.execute("ACL", args.toArray(byte[][]::new)));
                } catch (RuntimeException denied) {
                    answer = denied.getMessage();
                }
                if ("OK".equalsIgnoreCase(answer)) {
                    failures.add(command.get(0) + " is permitted to Redis user '" + user + "'");
                }
            }
        } catch (RuntimeException e) {
            failures.add("ACL self-check unavailable: " + e.getClass().getSimpleName());
        }
        Result result = new Result(failures.isEmpty(), List.copyOf(failures));
        Result previous = last.getAndSet(result);
        if (previous.passing() != result.passing()) {
            if (result.passing()) {
                log.info("budget fence store checks PASS: in-process rollback and eviction are closed");
            } else {
                log.warn("budget fence store checks FAIL ({}): {}. {}", mode.name().toLowerCase(java.util.Locale.ROOT),
                        failures, mode == Mode.ENFORCE
                                ? "Budgeted requests refuse 503 budget_recovering until they pass."
                                : "Budgets stay open; an in-process restore or eviction would not be detected.");
            }
        }
    }

    @Override
    public Health health() {
        Result result = last.get();
        return Health.up()
                .withDetail("mode", mode.name().toLowerCase(java.util.Locale.ROOT))
                .withDetail("passing", result.passing())
                .withDetail("failures", result.failures())
                .build();
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(Object reply) {
        return reply instanceof byte[] b ? new String(b, StandardCharsets.UTF_8) : String.valueOf(reply);
    }
}
