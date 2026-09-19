package dev.pointsman.gateway.ratelimit.recovery;

import dev.pointsman.gateway.ratelimit.BudgetTrustStore;
import dev.pointsman.gateway.ratelimit.ReservationManifest;
import dev.pointsman.gateway.redis.RedisScriptExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Slice S4a: THE CALLER of the apply script (design section 5), driven from OWED rows of {@code counter_reservation}
 * and nothing else - never from a journal record, never from a LEGACY row. Behind an explicit activation gate
 * ({@code pointsman.budget.reconcile.apply-enabled}, default false) that also requires the manifest and refuses a
 * Redis Cluster endpoint; with the gate off, nothing here runs on its own, and only a test's own OWED rows can be
 * applied through {@link #pass()}.
 *
 * <p>ONE OPERATION AT A TIME, CLAIMED FIRST. A pass claims up to {@code batch} rows - OWED, or APPLYING under an owner
 * whose lease ({@code lease-ms}) has expired - by moving them to APPLYING under this instance's owner id with the claim
 * time and an attempt count, {@code FOR UPDATE SKIP LOCKED}, so concurrent workers split the work and a worker that
 * died mid-pass loses its claims to the next worker after the lease. Each claimed row is applied through the script
 * with the operation's OWN recorded identity parameters (created time, lifetime, bucket width - fixed at creation,
 * never the caller's configuration) and the counter's absolute expiry horizon (the row's period end plus the reserve
 * grace); the status word is recorded on the row ({@code apply_status}) with the state it implies:
 * <ul>
 *   <li>{@code applied}, {@code duplicate} -> APPLIED (a duplicate is the lost-reply case: the marker says it was);</li>
 *   <li>a transient failure ({@code *_probe_failed}, {@code marker_failed}, {@code expire_failed}, {@code seq_failed},
 *       {@code horizon_failed}, {@code apply_failed}, a connection error) -> back to OWED, retried until
 *       {@code max-attempts}, then PRESERVED;</li>
 *   <li>anything the script refuses on principle ({@code too_late}, {@code counter_missing}, {@code counter_not_member},
 *       {@code epoch_missing}, {@code run_id_mismatch}, {@code generation_mismatch}, {@code result_negative},
 *       {@code result_out_of_domain}, {@code inconsistent}, {@code bad_parameters}, {@code marker_key_mismatch}, the
 *       wrong-type and not-integer statuses) -> PRESERVED, and the tag FENCED ({@code RECONCILE_PRESERVED}): the
 *       balance is not provably complete until a person or a recovery resolves it.</li>
 * </ul>
 * A crash between the Redis apply and the row update leaves an APPLYING row whose lease expires; the next claim
 * re-runs the script, which answers {@code duplicate}, and the row lands APPLIED with the counter touched once.
 *
 * <p>LEGACY ROWS ARE NEVER APPLIED. {@link #classify()} counts them by state - {@code LEGACY_APPLIED} and
 * {@code LEGACY_NONE} terminal, {@code LEGACY_UNKNOWN}, {@code LEGACY_NOT_APPLIED} and {@code LEGACY_FENCED} unresolved -
 * into gauges and marks the unresolved ones ({@code apply_status = legacy_unresolved}) for a person; it turns none of
 * them into OWED. The migration of unresolved legacy work is a recovery procedure, not a background job.
 */
@Component
public class ReconcileApplier {

    private static final Logger log = LoggerFactory.getLogger(ReconcileApplier.class);
    private static final dev.pointsman.gateway.observability.RateLimitedLog APPLY_LOG =
            new dev.pointsman.gateway.observability.RateLimitedLog(60_000);

    /** The reserve's grace beyond a period's end, the same the engine's cost TTL carries. */
    static final long BUCKET_GRACE_MILLIS = dev.pointsman.gateway.ratelimit.LimitRuleEngine.BUCKET_GRACE_MILLIS;

    private final ReservationManifest manifest;
    private final JdbcTemplate jdbc;
    private final RedisScriptExecutor redis;
    private final BudgetTrustStore trust;
    private final MeterRegistry meters;
    private final boolean gate;
    private final long lifetimeMs;
    private final long bucketMs;
    private final int maxAttempts;
    private final long leaseMs;
    private final int batch;
    private final String owner;
    private volatile boolean active;
    private volatile RedisScript<String> script;
    private final AtomicLong legacyUnresolved = new AtomicLong();
    private final AtomicLong legacyTerminal = new AtomicLong();
    private final AtomicLong owed = new AtomicLong();
    private final AtomicLong preserved = new AtomicLong();

    public ReconcileApplier(ReservationManifest manifest, ObjectProvider<JdbcTemplate> jdbc,
                            ObjectProvider<RedisScriptExecutor> redis, ObjectProvider<BudgetTrustStore> trust,
                            MeterRegistry meters,
                            @Value("${pointsman.budget.reconcile.apply-enabled:false}") boolean gate,
                            @Value("${pointsman.budget.reconcile.dedupe-lifetime-ms:3600000}") long lifetimeMs,
                            @Value("${pointsman.budget.reconcile.max-attempts:64}") int maxAttempts,
                            @Value("${pointsman.budget.reconcile.lease-ms:30000}") long leaseMs,
                            @Value("${pointsman.budget.reconcile.batch:100}") int batch) {
        if (lifetimeMs < 1000 || maxAttempts < 1 || leaseMs < 1000 || batch < 1) {
            throw new IllegalStateException("pointsman.budget.reconcile.* : dedupe-lifetime-ms and lease-ms must be at"
                    + " least 1000, max-attempts and batch positive");
        }
        this.manifest = manifest;
        this.jdbc = jdbc.getIfAvailable();
        this.redis = redis.getIfAvailable();
        this.trust = trust.getIfAvailable();
        this.meters = meters;
        this.gate = gate;
        this.lifetimeMs = lifetimeMs;
        this.bucketMs = lifetimeMs;
        this.maxAttempts = maxAttempts;
        this.leaseMs = leaseMs;
        this.batch = batch;
        this.owner = System.getenv().getOrDefault("HOSTNAME", "gateway") + ":" + ProcessHandle.current().pid();
        meters.gauge("pointsman.budget.reconcile.legacy_unresolved", legacyUnresolved);
        meters.gauge("pointsman.budget.reconcile.legacy_terminal", legacyTerminal);
        meters.gauge("pointsman.budget.reconcile.owed", owed);
        meters.gauge("pointsman.budget.reconcile.preserved", preserved);
        for (String outcome : new String[] {"applied", "duplicate", "retry", "preserved"}) {
            meters.counter("pointsman.budget.reconcile.apply", "outcome", outcome);
        }
        this.active = activate();
    }

    /** The gate: on only when asked, with the manifest on, a database, a counter store, and NOT a Redis Cluster. */
    private boolean activate() {
        if (!gate) return false;
        if (!manifest.enabled() || jdbc == null || redis == null || trust == null) {
            throw new IllegalStateException("pointsman.budget.reconcile.apply-enabled=true requires the reservation"
                    + " manifest (pointsman.budget.manifest.enabled), a database and a counter store");
        }
        if (redis.clusterMode()) {
            // The apply's keys share a hash tag, but nothing here ran on a cluster (design 9, U5): refused, not assumed.
            throw new IllegalStateException("pointsman.budget.reconcile.apply-enabled=true is not supported against a"
                    + " Redis Cluster endpoint: the apply has only been qualified on a single node");
        }
        log.warn("RECONCILE APPLY ACTIVE (pointsman.budget.reconcile.apply-enabled): OWED adjustments of the reservation"
                + " manifest are applied to the counter store by this instance ({}); LEGACY rows are never applied", owner);
        return true;
    }

    public boolean active() {
        return active;
    }

    /** One owned operation, as claimed. */
    record Claimed(UUID id, String tag, long generation, String counterKey, long deltaMicros, long createdMs,
                   long lifetimeMs, long bucketMs, long periodEndMs, int attempts) { }

    public record PassReport(int claimed, int applied, int retried, int preserved) { }

    @Scheduled(initialDelayString = "${pointsman.budget.reconcile.retry-interval-ms:1000}",
               fixedDelayString = "${pointsman.budget.reconcile.retry-interval-ms:1000}")
    void scheduled() {
        if (!active) return;
        try {
            pass();
        } catch (RuntimeException e) {
            String suffix = APPLY_LOG.allow("pass");
            if (suffix != null) log.warn("reconcile apply pass failed: {}{}", e.toString(), suffix);
        }
    }

    /** One pass: claim, apply, record. Public for tests, which create their own OWED rows; never touches LEGACY rows. */
    public PassReport pass() {
        if (jdbc == null || redis == null) return new PassReport(0, 0, 0, 0);
        List<Claimed> claimed = claim();
        int applied = 0;
        int retried = 0;
        int preservedNow = 0;
        for (Claimed op : claimed) {
            String status;
            try {
                status = apply(op);
            } catch (RuntimeException e) {
                status = "call_failed:" + e.getClass().getSimpleName();
            }
            switch (record(op, status)) {
                case "APPLIED" -> applied++;
                case "OWED" -> retried++;
                default -> preservedNow++;
            }
        }
        census();
        return new PassReport(claimed.size(), applied, retried, preservedNow);
    }

    private List<Claimed> claim() {
        Timestamp staleBefore = Timestamp.from(Instant.now().minusMillis(leaseMs));
        List<Map<String, Object>> rows = jdbc.queryForList(
                "update counter_reservation set apply_state = 'APPLYING', apply_owner = ?, apply_claimed_at = now(),"
                + " apply_attempts = apply_attempts + 1 where counter_reservation_id in ("
                + "  select counter_reservation_id from counter_reservation"
                + "  where apply_state = 'OWED' or (apply_state = 'APPLYING' and apply_claimed_at < ?)"
                + "  order by updated_at limit ? for update skip locked)"
                + " returning counter_reservation_id, counter_key, generation, apply_delta_micros, op_created_ms, op_lifetime_ms,"
                + " op_bucket_ms, period_end, apply_attempts", owner, staleBefore, batch);
        List<Claimed> claimed = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            String key = (String) r.get("counter_key");
            claimed.add(new Claimed((UUID) r.get("counter_reservation_id"), tagOf(key), ((Number) r.get("generation")).longValue(),
                    key, numberOr(r.get("apply_delta_micros"), Long.MIN_VALUE), numberOr(r.get("op_created_ms"), Long.MIN_VALUE),
                    numberOr(r.get("op_lifetime_ms"), lifetimeMs), numberOr(r.get("op_bucket_ms"), bucketMs),
                    ((Timestamp) r.get("period_end")).getTime(), ((Number) r.get("apply_attempts")).intValue()));
        }
        return claimed;
    }

    private static long numberOr(Object value, long fallback) {
        return value instanceof Number n ? n.longValue() : fallback;
    }

    /** The hash tag of a counter key: {tag}... */
    static String tagOf(String counterKey) {
        int close = counterKey.indexOf('}');
        return counterKey.startsWith("{") && close > 0 ? counterKey.substring(1, close) : counterKey;
    }

    private String apply(Claimed op) {
        if (op.deltaMicros() == Long.MIN_VALUE || op.createdMs() == Long.MIN_VALUE) {
            return "bad_parameters";   // an OWED row without its recorded identity: never sent to the script
        }
        RedisScript<String> s = script;
        if (s == null) script = s = redis.stringScript("lua/reconcile_delta.lua");
        String bucket = op.counterKey() + ":applied:" + Math.floorDiv(op.createdMs(), op.bucketMs());
        String epoch = "{" + op.tag() + "}:budget:epoch";
        String counters = "{" + op.tag() + "}:budget:counters";
        long horizon = op.periodEndMs() + BUCKET_GRACE_MILLIS;
        return redis.evalString(s, List.of(op.counterKey(), bucket, epoch, counters),
                op.id() + ":g" + op.generation(), Long.toString(op.deltaMicros()), Long.toString(op.generation()),
                Long.toString(op.lifetimeMs()), Long.toString(op.createdMs()), Long.toString(op.bucketMs()), Long.toString(horizon));
    }

    /** Records the status and the state it implies on the row; returns the state. A row another worker reclaimed
     *  meanwhile (the lease expired during a long call) is left to that worker: the update is guarded by ownership. */
    private String record(Claimed op, String status) {
        String state;
        String outcome;
        if (status.equals("applied") || status.equals("duplicate")) {
            state = "APPLIED";
            outcome = status;
        } else if (transient_(status)) {
            if (op.attempts() >= maxAttempts) {
                state = "PRESERVED";
                outcome = "preserved";
            } else {
                state = "OWED";
                outcome = "retry";
            }
        } else {
            state = "PRESERVED";
            outcome = "preserved";
        }
        int n = jdbc.update("update counter_reservation set apply_state = ?, apply_status = ?, updated_at = now()"
                + " where counter_reservation_id = ? and apply_state = 'APPLYING' and apply_owner = ?",
                state, status.length() > 200 ? status.substring(0, 200) : status, op.id(), owner);
        meters.counter("pointsman.budget.reconcile.apply", "outcome", outcome).increment();
        if (n == 0) {
            // Reclaimed by another worker after our lease expired: its own re-run answers duplicate. Nothing lost.
            meters.counter("pointsman.budget.reconcile.apply", "outcome", "reclaimed").increment();
            return "RECLAIMED";
        }
        if (state.equals("PRESERVED")) {
            String suffix = APPLY_LOG.allow("preserved");
            if (suffix != null) {
                log.warn("owed adjustment {} on {} (generation {}, {} micros) PRESERVED after {} attempt(s): {}; the tag is"
                        + " fenced until a recovery or an operator resolves it{}", op.id(), op.counterKey(), op.generation(),
                        op.deltaMicros(), op.attempts(), status, suffix);
            }
            if (trust != null) trust.fence(op.tag(), op.generation(), BudgetTrustStore.FenceReason.RECONCILE_PRESERVED);
        }
        return state;
    }

    /** Statuses a retry may resolve: a denied or failed command, a lost connection. Everything else is principled. */
    static boolean transient_(String status) {
        return status.startsWith("apply_probe_failed") || status.startsWith("marker_probe_failed")
                || status.startsWith("ttl_probe_failed") || status.startsWith("marker_failed")
                || status.startsWith("expire_failed") || status.startsWith("seq_failed")
                || status.startsWith("horizon_failed") || status.startsWith("apply_failed")
                || status.startsWith("call_failed");
    }

    private void census() {
        owed.set(count("apply_state in ('OWED', 'APPLYING')"));
        preserved.set(count("apply_state = 'PRESERVED'"));
    }

    private long count(String where) {
        Long n = jdbc.queryForObject("select count(*) from counter_reservation where " + where, Long.class);
        return n == null ? 0 : n;
    }

    /**
     * The LEGACY census (design 6b): terminal states counted, unresolved states counted AND marked for a person.
     * Turns nothing into OWED - by design, not by omission.
     */
    public Map<String, Long> classify() {
        if (jdbc == null) return Map.of();
        Map<String, Long> census = new java.util.LinkedHashMap<>();
        for (Map<String, Object> r : jdbc.queryForList("select apply_state, count(*) as n from counter_reservation"
                + " where apply_state like 'LEGACY_%' group by apply_state order by apply_state")) {
            census.put((String) r.get("apply_state"), ((Number) r.get("n")).longValue());
        }
        long terminal = census.getOrDefault("LEGACY_APPLIED", 0L) + census.getOrDefault("LEGACY_NONE", 0L);
        long unresolved = census.getOrDefault("LEGACY_UNKNOWN", 0L) + census.getOrDefault("LEGACY_NOT_APPLIED", 0L)
                + census.getOrDefault("LEGACY_FENCED", 0L);
        legacyTerminal.set(terminal);
        legacyUnresolved.set(unresolved);
        jdbc.update("update counter_reservation set apply_status = 'legacy_unresolved' where apply_state in"
                + " ('LEGACY_UNKNOWN', 'LEGACY_NOT_APPLIED', 'LEGACY_FENCED') and apply_status is distinct from 'legacy_unresolved'");
        return census;
    }
}
