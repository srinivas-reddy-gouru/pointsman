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

    record Result(boolean passing, List<String> failures, long checkedAtMillis) { }

    private final LettuceConnectionFactory counterFactory;
    private final Mode mode;
    private final long staleAfterMillis;
    private final java.util.function.LongSupplier clock;
    private final AtomicReference<Result> last = new AtomicReference<>(new Result(true, List.of(), 0));
    /** THE INSPECTION SEAM. Null means "there is no store to inspect" (Redis off). Production derives it from the
     *  factory; tests replace it, because single-flight and coalescing are behavioural properties that need an
     *  inspection which can be HELD OPEN to test deterministically - through a real Redis they would be races. */
    private final java.util.function.Supplier<Result> inspector;
    /** How long a recovery recheck will keep trying for the single-inspection permit before giving up and
     *  leaving the periodic sweep as the fallback. Operator-settable: it trades how quickly budgets unfence
     *  after a transient outage against how long a recheck thread may sit waiting behind a slow inspection. */
    private final long recheckWaitMillis;

    /** Shipped wait ({@code pointsman.budget.fence.recheck-wait-ms}). */
    static final long DEFAULT_RECHECK_WAIT_MS = 30_000L;

    // Two constructors, so the injected one must say so: without this Spring finds no candidate and asks for a no-arg
    // constructor ("No default constructor found" - the fault rehearsal's gateways refused to boot on exactly that).
    @org.springframework.beans.factory.annotation.Autowired
    public BudgetStoreChecks(@Nullable @Qualifier("counterConnectionFactory") LettuceConnectionFactory counterFactory,
                             @Value("${pointsman.budget.fence.store-checks:report}") String mode,
                             MeterRegistry meters,
                             @Value("${pointsman.budget.fence.store-check-ms:60000}") long checkMillis,
                             @Value("${pointsman.budget.fence.recheck-wait-ms:30000}") long recheckWaitMillis) {
        this(counterFactory, mode, meters, checkMillis, System::currentTimeMillis, null, recheckWaitMillis);
    }

    BudgetStoreChecks(@Nullable LettuceConnectionFactory counterFactory, String mode, MeterRegistry meters,
                      long checkMillis, java.util.function.LongSupplier clock) {
        this(counterFactory, mode, meters, checkMillis, clock, null, DEFAULT_RECHECK_WAIT_MS);
    }

    BudgetStoreChecks(@Nullable LettuceConnectionFactory counterFactory, String mode, MeterRegistry meters,
                      long checkMillis, java.util.function.LongSupplier clock,
                      @Nullable java.util.function.Supplier<Result> inspector) {
        this(counterFactory, mode, meters, checkMillis, clock, inspector, DEFAULT_RECHECK_WAIT_MS);
    }

    BudgetStoreChecks(@Nullable LettuceConnectionFactory counterFactory, String mode, MeterRegistry meters,
                      long checkMillis, java.util.function.LongSupplier clock,
                      @Nullable java.util.function.Supplier<Result> inspector, long recheckWaitMillis) {
        this.recheckWaitMillis = recheckWaitMillis;
        this.inspector = inspector != null ? inspector : (counterFactory == null ? null : this::inspectStore);
        this.counterFactory = counterFactory;
        this.mode = Mode.valueOf(mode.trim().toUpperCase(java.util.Locale.ROOT));
        this.staleAfterMillis = Math.max(checkMillis, 1) * 3;
        this.clock = clock;
        Gauge.builder("pointsman.budget.store_checks_failing", last, r -> r.get().passing() ? 0 : 1)
                .description("1 while the budget fence's store checks (ACL denials, noeviction) fail").register(meters);
        // A result older than three check intervals is stale: the checks have stopped running (a held scheduler thread,
        // a wedged connection). Reported, not enforced (review of the stores smoke): expiring a PASS under enforce would
        // turn a scheduler stall into a budget outage, so a stale pass keeps admitting and an operator can alert on this.
        Gauge.builder("pointsman.budget.store_checks_stale", this, c -> c.stale() ? 1 : 0)
                .description("1 while the budget fence's store checks have not run recently").register(meters);
    }

    /** True when the last result is older than three check intervals, or no check has run yet. */
    boolean stale() {
        long checkedAt = last.get().checkedAtMillis();
        return checkedAt == 0 || clock.getAsLong() - checkedAt > staleAfterMillis;
    }

    /** Publish a result (the check's own step, and the seam the staleness tests drive). */
    void publish(Result result) {
        Result previous = last.getAndSet(result);
        if (previous.passing() != result.passing()) {
            if (result.passing()) {
                log.info("budget fence store checks PASS: in-process rollback and eviction are closed");
            } else {
                log.warn("budget fence store checks FAIL ({}): {}. {}", mode.name().toLowerCase(java.util.Locale.ROOT),
                        result.failures(), mode == Mode.ENFORCE
                                ? "Budgeted requests refuse 503 budget_recovering until they pass."
                                : "Budgets stay open; an in-process restore or eviction would not be detected.");
            }
        }
    }

    /** Whether a failing check fences budgets now. */
    public boolean enforcing() {
        return mode == Mode.ENFORCE && !last.get().passing();
    }

    /** ONE CHECK AT A TIME PER GATEWAY - the scheduled check and a recovery recheck share this permit, so a
     *  recovering counter store never sees two inspections at once from the same process. */
    private final java.util.concurrent.Semaphore single = new java.util.concurrent.Semaphore(1);
    /** Coalesces a burst of recovery events into at most one queued recheck. */
    private final java.util.concurrent.atomic.AtomicBoolean queued = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.ExecutorService rechecks =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "budget-store-recheck");
                t.setDaemon(true);
                return t;
            });

    /**
     * The counter breaker closed: ASK for a fresh check, never declare the budgets safe. A recovering store used
     * to keep every budgeted tag fenced until the next scheduled sweep - up to a full check interval of
     * {@code 503 budget_recovering} after the store was already answering (65.6 s in the 16 September pause run).
     *
     * <p>Asking is all this does. The check still reads the store, still requires the ACL denials and
     * {@code noeviction}, and still publishes PASS only on its own evidence; epoch validation and operator
     * attestation for genuine counter loss are untouched. The periodic check remains the fallback.
     *
     * <p>Called from the breaker's success path, which runs ON A RequestThread: it must not block or throw there,
     * so it hands off to a daemon thread and returns.
     */
    public void requestRecheck(String why) {
        if (inspector == null || !queued.compareAndSet(false, true)) {
            return;   // nothing to check, or a recheck is already queued - coalesced
        }
        try {
            rechecks.execute(() -> {
                // THE FLAG SURVIVES UNTIL AN INSPECTION CONSUMES IT, and the wait is a bounded RETRY. The first
                // version cleared `queued` on entry and gave up after a single two-second attempt: a scheduled
                // sweep holding the permit slightly longer than that would then publish its own result - taken
                // BEFORE the store recovered, so failing - while this worker had already returned. With the
                // breaker now closed no further close event was coming, and recovery silently fell back to the
                // periodic sweep: precisely the wait this exists to remove, reintroduced by the giving-up path.
                boolean acquired = false;
                // Wall clock on purpose: `clock` is the injectable result-timestamp source and does not advance
                // in tests, which would turn this bound into a spin.
                long deadline = System.currentTimeMillis() + recheckWaitMillis;
                try {
                    while (!acquired && System.currentTimeMillis() < deadline) {
                        acquired = single.tryAcquire(200, java.util.concurrent.TimeUnit.MILLISECONDS);
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                if (!acquired) {
                    queued.set(false);   // a later event may queue again; the periodic check stays the fallback
                    log.warn("budget fence store checks: a recovery recheck ({}) could not start within {} ms - "
                            + "budgets stay fenced until the scheduled check passes", why, recheckWaitMillis);
                    return;
                }
                queued.set(false);       // CONSUMED: an event arriving from here on earns its own recheck
                try {
                    log.info("budget fence store checks re-running: {}", why);
                    runCheck();
                } finally {
                    single.release();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException shuttingDown) {
            queued.set(false);
        }
    }

    @jakarta.annotation.PreDestroy
    void stopRechecks() {
        rechecks.shutdownNow();
    }

    /** Registered on the counter breaker's close edge. Optional: the breaker is absent with Redis off. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void observeCounterBreaker(dev.pointsman.gateway.redis.RedisBreaker breaker) {
        breaker.onClose(() -> requestRecheck("the counter-store breaker closed"));
    }

    @Scheduled(initialDelayString = "0", fixedDelayString = "${pointsman.budget.fence.store-check-ms:60000}")
    public void check() {
        if (inspector == null) {
            return;
        }
        if (!single.tryAcquire()) {
            return;   // a recovery recheck is reading the store right now; its result is the fresher one
        }
        try {
            runCheck();
        } finally {
            single.release();
        }
    }

    /** Publishes what the inspection actually found - PASS is never asserted on the strength of a recovery event. */
    private void runCheck() {
        publish(inspector.get());
    }

    private Result inspectStore() {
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
                } catch (RuntimeException inspectionFailed) {
                    // AN EXCEPTION IS NOT PROOF OF DENIAL. ACL DRYRUN answers a denied command with an
                    // ordinary reply ("This user has no permissions to run the ... command"), so throwing
                    // means the CHECK did not run - a lost connection, a server error, an unsupported
                    // form. Reading that as "denied" let any inspection failure certify the very ACL it
                    // never inspected, which is the same class of mistake as reading missing telemetry
                    // as zero pressure. Unverified is a FAILURE: the fence stays closed until it is read.
                    failures.add(command.get(0) + " denial unverified: "
                            + inspectionFailed.getClass().getSimpleName());
                    continue;
                }
                // THREE OUTCOMES, NOT TWO. "OK" is permitted. A RECOGNISED denial is denied. Anything else -
                // a null reply (which text() renders as the string "null"), an empty reply, a message this
                // code does not recognise - is a reply that was never interpreted, and treating it as denial
                // was the exception branch's mistake wearing a different costume: the check would pass having
                // established nothing. Redis phrases every ACL DRYRUN refusal with "no permissions" (the
                // command, key and channel forms alike), so that is the only shape read as a denial.
                String reply = answer == null ? "" : answer;
                if ("OK".equalsIgnoreCase(reply)) {
                    failures.add(command.get(0) + " is permitted to Redis user '" + user + "'");
                } else if (!reply.toLowerCase(java.util.Locale.ROOT).contains("no permissions")) {
                    failures.add(command.get(0) + " denial unverified: unrecognised ACL DRYRUN reply "
                            + (answer == null ? "(null)" : "'" + answer + "'"));
                }
            }
        } catch (RuntimeException e) {
            failures.add("ACL self-check unavailable: " + e.getClass().getSimpleName());
        }
        return new Result(failures.isEmpty(), List.copyOf(failures), clock.getAsLong());
    }

    @Override
    public Health health() {
        Result result = last.get();
        return Health.up()
                .withDetail("mode", mode.name().toLowerCase(java.util.Locale.ROOT))
                .withDetail("passing", result.passing())
                .withDetail("failures", result.failures())
                .withDetail("lastCheckAgeMs", result.checkedAtMillis() == 0 ? -1 : clock.getAsLong() - result.checkedAtMillis())
                .withDetail("stale", stale())
                .build();
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String text(Object reply) {
        return reply instanceof byte[] b ? new String(b, StandardCharsets.UTF_8) : String.valueOf(reply);
    }
}
