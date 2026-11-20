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
 *       {@code max-attempts}, then PRESERVED. A call that throws ends the pass: the rest of the batch goes back to OWED
 *       unattempted ({@code not_attempted:*}, its attempt given back), and so does a call the open breaker refused -
 *       max-attempts counts calls that reached the store, never calls that were not made;</li>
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

    /** The status of an operation this pass did not send: the breaker was open, or the store failed earlier in the pass. */
    static final String NOT_ATTEMPTED = "not_attempted:";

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
        for (String outcome : new String[] {"applied", "duplicate", "retry", "deferred", "preserved", "void"}) {
            meters.counter("pointsman.budget.reconcile.apply", "outcome", outcome);
        }
        this.active = activate();
    }

    /** The gate: on only when asked, with the manifest on, a database, a counter store, and NOT a Redis Cluster. */
    private boolean activate() {
        if (!gate) {
            if (manifest.transactionFirst()) {
                // Slice S4b: settlements would write OWED rows nobody applies, and every counter would hold its
                // estimate forever. Refused at boot rather than discovered as a budget that never recovers.
                throw new IllegalStateException("pointsman.budget.reconcile.transaction-first=true requires"
                        + " pointsman.budget.reconcile.apply-enabled=true: the owed adjustments it writes need the applier");
            }
            return false;
        }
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

    /** A scheduled run drains: batches follow one another while they come back full, bounded to about one interval,
     *  so the applier keeps up with the settlement rate (two operations per request at 200 requests per second is
     *  400 per second; one batch of 100 per second would fall behind forever). */
    @Scheduled(initialDelayString = "${pointsman.budget.reconcile.retry-interval-ms:1000}",
               fixedDelayString = "${pointsman.budget.reconcile.retry-interval-ms:1000}")
    void scheduled() {
        if (!active) return;
        try {
            long until = System.currentTimeMillis() + 2_000;
            PassReport r;
            // Keep draining only while batches come back full AND nothing had to wait: a batch whose operations went back
            // to OWED would be claimed again at once, and the gate 2 pause drill (25 September 2026) spent max-attempts
            // that way in seconds, re-claiming the same rows while the counter-store breaker was open.
            while ((r = pass()).claimed() >= batch && r.retried() == 0 && System.currentTimeMillis() < until) {
                // keep draining
            }
            census();   // once per run, not per batch: the second in-line attempt counted a 4.6 M-row table per batch
        } catch (RuntimeException e) {
            String suffix = APPLY_LOG.allow("pass");
            if (suffix != null) log.warn("reconcile apply pass failed: {}{}", e.toString(), suffix);
        }
    }

    /**
     * One pass: claim a batch, apply each operation through the script, record the whole batch in ONE ownership-guarded
     * update. The first version recorded one row at a time with a trust lookup per operation and fell behind the
     * settlement rate (190 applied per second against 320 arriving in the S4b measurement); the database side is now
     * two statements per batch and the trust row is read once per tag per batch. Public for tests, which create their
     * own OWED rows; never touches LEGACY rows.
     */
    public PassReport pass() {
        if (jdbc == null || redis == null) return new PassReport(0, 0, 0, 0);
        List<Claimed> claimed = claim();
        if (claimed.isEmpty()) {
            return new PassReport(0, 0, 0, 0);
        }
        Map<String, Map<String, Object>> trustByTag = new java.util.HashMap<>();
        List<Object[]> updates = new ArrayList<>(claimed.size());
        List<String> states = new ArrayList<>(claimed.size());
        List<String> outcomes = new ArrayList<>(claimed.size());
        java.util.Set<String> fenced = new java.util.HashSet<>();
        List<Claimed> preservedOps = new ArrayList<>();
        // THE STORE, NOT THE OPERATION (gate 2 pause drill, 25 September 2026). A call that throws says the counter store
        // is unreachable, not that this operation is bad: the rest of the batch is NOT attempted - it goes back to OWED
        // with its claim's attempt given back - and a call the open breaker refused never reached the store, so it is no
        // attempt either. max-attempts counts calls that reached the store; before, a 1.5 s pause spent all 64 on calls
        // that were never made, PRESERVED operations whose apply had in fact landed, and fenced the tag.
        boolean storeUnavailable = false;
        for (Claimed op : claimed) {
            String status;
            if (storeUnavailable) {
                status = NOT_ATTEMPTED + "store_unavailable";
            } else {
                try {
                    status = apply(op, trustByTag);
                } catch (dev.pointsman.gateway.redis.RedisBreaker.RedisBreakerOpenException e) {
                    status = NOT_ATTEMPTED + "breaker_open";
                    storeUnavailable = true;
                } catch (RuntimeException e) {
                    status = "call_failed:" + e.getClass().getSimpleName();
                    storeUnavailable = true;
                }
            }
            boolean attempted = !status.startsWith(NOT_ATTEMPTED);
            String state = stateFor(op, status);
            states.add(state);
            outcomes.add(switch (state) {
                case "APPLIED" -> status;
                case "VOID" -> "void";
                case "OWED" -> attempted ? "retry" : "deferred";
                default -> "preserved";
            });
            updates.add(new Object[] {op.tag(), op.generation(), state, op.id(), owner,
                    state, status.length() > 200 ? status.substring(0, 200) : status, attempted ? 0 : 1, op.id(), owner});
            if (state.equals("PRESERVED")) {
                preservedOps.add(op);
                String suffix = APPLY_LOG.allow("preserved");
                if (suffix != null) {
                    log.warn("owed adjustment {} on {} (generation {}, {} micros) PRESERVED after {} attempt(s): {}; the tag is"
                            + " fenced until a recovery or an operator resolves it{}", op.id(), op.counterKey(), op.generation(),
                            op.deltaMicros(), op.attempts(), status, suffix);
                }
            }
        }
        // PRESERVED is terminal to the ordinary claim loop. Its durable fence must therefore land in
        // the SAME statement, not in a later call that a crash can skip forever. Fence the current
        // trust row, retaining its generation: an old operation is exactly the case where fencing
        // only op.generation would update nothing. A missing trust row is created FENCED so normal
        // bootstrap cannot mistake an orphan obligation for a new, unspent tag.
        int[] written = jdbc.batchUpdate("with fenced_tag as ("
                + " insert into budget_trust (tag, generation, state)"
                + " select ?, ?, 'FENCED' where ? = 'PRESERVED' and exists ("
                + " select 1 from counter_reservation where counter_reservation_id = ?"
                + " and apply_state = 'APPLYING' and apply_owner = ?)"
                + " on conflict (tag) do update set state = 'FENCED', updated_at = now() returning tag)"
                + " update counter_reservation set apply_state = ?, apply_status = ?, apply_attempts = apply_attempts - ?, updated_at = now()"
                + " where counter_reservation_id = ? and apply_state = 'APPLYING' and apply_owner = ?", updates);
        int applied = 0;
        int retried = 0;
        int preservedNow = 0;
        for (int i = 0; i < states.size(); i++) {
            String outcome = outcomes.get(i);
            if (written[i] == 0) {
                outcome = "reclaimed";   // another worker took it after our lease expired: its re-run answers duplicate
            } else {
                switch (states.get(i)) {
                    case "APPLIED", "VOID" -> applied++;
                    case "OWED" -> retried++;
                    default -> preservedNow++;
                }
            }
            meters.counter("pointsman.budget.reconcile.apply", "outcome", outcome).increment();
        }
        if (trust != null) {
            for (Claimed op : preservedOps) {
                if (fenced.add(op.tag())) {
                    // Invalidate after commit. Do not write the fence a second time: a later
                    // attestation could legitimately have changed its generation in the meantime.
                    trust.invalidate(op.tag());
                    meters.counter("pointsman.budget.fenced", "reason",
                            BudgetTrustStore.FenceReason.RECONCILE_PRESERVED.wire()).increment();
                }
            }
        }
        return new PassReport(claimed.size(), applied, retried, preservedNow);
    }

    /** The gauges, from the pending-work index: once per scheduled run (tests call it directly). */
    void census() {
        owed.set(count("apply_state in ('OWED', 'APPLYING')"));
        preserved.set(count("apply_state = 'PRESERVED'"));
    }

    /** The state a status implies for the row. */
    private String stateFor(Claimed op, String status) {
        if (status.startsWith(NOT_ATTEMPTED)) return "OWED";   // never sent: no attempt spent, never preserved for it
        if (status.equals("applied") || status.equals("duplicate")) return "APPLIED";
        if (status.equals("void_included_settled")) return "VOID";
        if (transient_(status)) return op.attempts() >= maxAttempts ? "PRESERVED" : "OWED";
        return "PRESERVED";
    }

    private List<Claimed> claim() {
        Timestamp staleBefore = Timestamp.from(Instant.now().minusMillis(leaseMs));
        List<Map<String, Object>> rows = jdbc.queryForList(
                "update counter_reservation set apply_state = 'APPLYING', apply_owner = ?, apply_claimed_at = now(),"
                + " apply_attempts = apply_attempts + 1 where counter_reservation_id in ("
                + "  select counter_reservation_id from counter_reservation"
                + "  where apply_state = 'OWED' or (apply_state = 'APPLYING' and apply_claimed_at < ?)"
                + "  limit ? for update skip locked)"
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

    /**
     * Slice S5, the retirement rules of design section 6 in the manual-recovery scope, decided BEFORE the script from
     * the tag's durable trust row: an operation of a FUTURE generation is refused (the trust store does not know it);
     * one of the LIVE generation applies; one of an OLDER generation is VOID when the current recovery's inclusions
     * hold its reservation as SETTLED (the recovered balance already contains the actual), and PRESERVED otherwise -
     * an inclusion at the bound would need the bound-to-recovery adjustment of design 4.5, which this scope does not
     * implement, and NO inclusion (every attestation) means coverage is not established. Never a decision from a
     * generation number alone.
     */
    private String retirement(Claimed op, Map<String, Map<String, Object>> trustByTag) {
        Map<String, Object> trustRow = trustByTag.computeIfAbsent(op.tag(), tag -> {
            try {
                return jdbc.queryForMap("select generation, recovery_id from budget_trust where tag = ?", tag);
            } catch (org.springframework.dao.EmptyResultDataAccessException none) {
                return Map.of();
            }
        });
        if (trustRow.isEmpty()) return "trust_missing";
        long live = ((Number) trustRow.get("generation")).longValue();
        if (op.generation() > live) return "refuse_future_generation";
        if (op.generation() == live) return null;   // apply in the live generation (the script re-checks the epoch)
        Object recovery = trustRow.get("recovery_id");
        if (recovery == null) return "preserved_no_inclusion";
        List<String> basis = jdbc.queryForList("select basis from recovery_inclusions where recovery_id = ? and counter_reservation_id = ?",
                String.class, recovery, op.id());
        if (basis.isEmpty()) return "preserved_no_inclusion";
        if (basis.get(0).equals("SETTLED")) return "void_included_settled";
        return "preserved_unresolved_bound_inclusion";   // design 4.5's adjustment: not in this scope
    }

    private String apply(Claimed op, Map<String, Map<String, Object>> trustByTag) {
        if (op.deltaMicros() == Long.MIN_VALUE || op.createdMs() == Long.MIN_VALUE) {
            return "bad_parameters";   // an OWED row without its recorded identity: never sent to the script
        }
        String retired = retirement(op, trustByTag);
        if (retired != null) return retired;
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

    /** Statuses a retry may resolve: a denied or failed command, a lost connection. Everything else is principled. */
    static boolean transient_(String status) {
        return status.startsWith("apply_probe_failed") || status.startsWith("marker_probe_failed")
                || status.startsWith("ttl_probe_failed") || status.startsWith("marker_failed")
                || status.startsWith("expire_failed") || status.startsWith("seq_failed")
                || status.startsWith("horizon_failed") || status.startsWith("apply_failed")
                || status.startsWith("call_failed");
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
