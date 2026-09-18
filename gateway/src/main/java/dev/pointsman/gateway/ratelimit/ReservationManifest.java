package dev.pointsman.gateway.ratelimit;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * SLICE S2 OF THE RECONCILE RECOVERY DESIGN, AS A MEASUREMENT PROTOTYPE BEHIND A FLAG (default off): the durable
 * reservation manifest of budget-recovery.md 4.2 written IN LINE with admission and settlement, so that the
 * request-path cost the slice-S1 benchmark could only estimate is measured on the real path against the same
 * baseline. Nothing here recovers anything yet: no apply script, no replay, no retirement - the rows are written,
 * transitioned and timed, and that is all the flag does.
 *
 * <p>Order, from the design's section 6a: R1 PREPARE (one transaction, one row per cost counter, BEFORE the reserve
 * script), R2 the reserve, R3 ADMITTED or REFUSED (before any dispatch, never deferred to settlement), S1 SETTLE
 * (the charges and the SETTLED transition in one transaction, BEFORE any counter adjustment). Failure of the
 * PREPARE or the transition propagates to the engine's admission failure path (the budget fails closed on enforcing
 * caps, D1); failure of the SETTLE is counted on the reconcile stage.
 *
 * <p>The tables are created by this component when the flag is on ({@code CREATE TABLE IF NOT EXISTS}, the exact DDL
 * the slice-S1 harness uses), not by a migration: a shipped migration is the implementation slice's decision, after
 * the design is approved. {@code pointsman.budget.manifest.enabled=true} is a QUALIFICATION setting.
 */
@Component
public class ReservationManifest {

    private static final Logger log = LoggerFactory.getLogger(ReservationManifest.class);

    /** One cost counter's reservation, as the engine knows it before the reserve script runs. */
    public record Entry(UUID counterReservationId, String counterKey, UUID ruleId, String bucketId,
                        Instant periodStart, Instant periodEnd, long reservedMicros, long upperBoundMicros, long generation) { }

    /** The row states the engine records; PREPARED is the row's birth, SETTLED is written by settle(). */
    public enum Transition { PREPARED, ADMITTED, REFUSED, UNKNOWN, RELEASED, SETTLED }

    private final boolean enabled;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final String instanceId;
    private final Timer prepare, transition, settle;

    @org.springframework.beans.factory.annotation.Autowired   // two constructors: this one is Spring's
    public ReservationManifest(@Value("${pointsman.budget.manifest.enabled:false}") boolean enabled,
                               ObjectProvider<JdbcTemplate> jdbc,
                               ObjectProvider<org.springframework.transaction.PlatformTransactionManager> txManager,
                               MeterRegistry meters) {
        this.enabled = enabled && jdbc.getIfAvailable() != null && txManager.getIfAvailable() != null;
        this.jdbc = enabled ? jdbc.getIfAvailable() : null;
        this.tx = this.enabled ? new TransactionTemplate(txManager.getIfAvailable()) : null;
        this.instanceId = System.getenv().getOrDefault("HOSTNAME", "gateway") + ":" + ProcessHandle.current().pid();
        this.prepare = timer(meters, "prepare");
        this.transition = timer(meters, "transition");
        this.settle = timer(meters, "settle");
        if (this.enabled) {
            createTables();
            log.warn("RESERVATION MANIFEST PROTOTYPE ENABLED (pointsman.budget.manifest.enabled): every cost reservation"
                    + " writes counter_reservation rows in line with admission and usage_charges rows at settlement, for the"
                    + " slice-S2 measurement. Nothing is recovered from them yet.");
        }
    }

    /** For tests and doubles: an instance that records nothing and is not enabled. */
    protected ReservationManifest(MeterRegistry meters) {
        this.enabled = false;
        this.jdbc = null;
        this.tx = null;
        this.instanceId = "test";
        this.prepare = timer(meters, "prepare");
        this.transition = timer(meters, "transition");
        this.settle = timer(meters, "settle");
    }

    private static Timer timer(MeterRegistry meters, String stage) {
        return Timer.builder("pointsman.budget.manifest").tag("tx", stage)
                .publishPercentiles(0.5, 0.9, 0.99, 0.999).register(meters);
    }

    public boolean enabled() {
        return enabled;
    }

    void createTables() {
        jdbc.execute("create table if not exists counter_reservation ("
                + "counter_reservation_id uuid primary key, request_id uuid, instance_id text not null,"
                + " generation bigint not null, counter_key text not null, rule_id uuid not null, bucket_id text not null,"
                + " period_start timestamptz not null, period_end timestamptz not null,"
                + " reserved_micros bigint not null, upper_bound_micros bigint not null, state text not null,"
                + " settled_micros bigint, evidence_seq bigint, apply_state text, apply_status text,"
                + " created_at timestamptz not null default now(), updated_at timestamptz not null default now())");
        jdbc.execute("create index if not exists idx_cr_request on counter_reservation(request_id)");
        jdbc.execute("create index if not exists idx_cr_counter_state on counter_reservation(counter_key, bucket_id, state)");
        jdbc.execute("create index if not exists idx_cr_evidence_seq on counter_reservation(evidence_seq)");
        jdbc.execute("create sequence if not exists evidence_seq_seq");
        jdbc.execute("create table if not exists usage_charges (event_id uuid not null, counter_reservation_id uuid not null,"
                + " counter_key text not null, rule_id uuid not null, bucket_id text not null, micros bigint not null,"
                + " generation bigint not null, evidence_seq bigint not null, primary key (event_id, counter_reservation_id))");
        jdbc.execute("create index if not exists idx_uc_counter on usage_charges(counter_key, bucket_id, evidence_seq)");
    }

    /** R1: the rows PREPARED, one transaction, with the tag's durable watermark read in it (the caller passes it on). */
    public List<UUID> prepare(UUID requestId, String tag, List<Entry> entries) {
        if (!enabled || entries.isEmpty()) return List.of();
        long t = System.nanoTime();
        List<UUID> ids = new ArrayList<>(entries.size());
        tx.executeWithoutResult(status -> {
            jdbc.queryForList("select max_durable_seq from budget_trust where tag = ?", Long.class, tag);
            List<Object[]> batch = new ArrayList<>(entries.size());
            for (Entry e : entries) {
                ids.add(e.counterReservationId());
                batch.add(new Object[] {e.counterReservationId(), requestId, instanceId, e.generation(), e.counterKey(), e.ruleId(),
                        e.bucketId(), Timestamp.from(e.periodStart()), Timestamp.from(e.periodEnd()), e.reservedMicros(), e.upperBoundMicros()});
            }
            jdbc.batchUpdate("insert into counter_reservation (counter_reservation_id, request_id, instance_id, generation, counter_key,"
                    + " rule_id, bucket_id, period_start, period_end, reserved_micros, upper_bound_micros, state)"
                    + " values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PREPARED')", batch);
        });
        prepare.record(System.nanoTime() - t, java.util.concurrent.TimeUnit.NANOSECONDS);
        return ids;
    }

    /** R3: ADMITTED before any dispatch, REFUSED when the reserve wrote nothing, UNKNOWN when the store call threw,
     *  RELEASED for a refund before dispatch - with the generation the reserve was really made in. */
    public void transition(List<UUID> ids, Transition to, long generation) {
        if (!enabled || ids.isEmpty()) return;
        long t = System.nanoTime();
        List<Object[]> batch = new ArrayList<>(ids.size());
        for (UUID id : ids) batch.add(new Object[] {to.name(), generation, id});
        tx.executeWithoutResult(status -> jdbc.batchUpdate(
                "update counter_reservation set state = ?, generation = ?, updated_at = now() where counter_reservation_id = ?", batch));
        transition.record(System.nanoTime() - t, java.util.concurrent.TimeUnit.NANOSECONDS);
    }

    /**
     * S1: the charges and the SETTLED transition, one transaction, under the tag's shared trust lock - IDEMPOTENT on
     * the settlement's event id, which the caller supplies (the design's S3: the id the journal's settled record
     * carries, so a replay after a rolled-back transaction or a lost commit acknowledgement re-runs the same S1 and
     * lands the same rows exactly once). A rolled-back S1 leaves nothing of this behind - no charge, no OWED; what
     * survives it is the journal record that names the event, never these rows.
     */
    public void settle(List<UUID> ids, String tag, long actualMicros, long generation, List<Entry> entries, UUID eventId) {
        if (!enabled || ids.isEmpty()) return;
        long t = System.nanoTime();
        tx.executeWithoutResult(status -> {
            jdbc.queryForList("select generation from budget_trust where tag = ? for share", Long.class, tag);
            List<Object[]> charges = new ArrayList<>(entries.size());
            List<Object[]> updates = new ArrayList<>(entries.size());
            for (Entry e : entries) {
                charges.add(new Object[] {eventId, e.counterReservationId(), e.counterKey(), e.ruleId(), e.bucketId(), actualMicros, generation});
                updates.add(new Object[] {actualMicros, e.counterReservationId()});
            }
            jdbc.batchUpdate("insert into usage_charges (event_id, counter_reservation_id, counter_key, rule_id, bucket_id, micros,"
                    + " generation, evidence_seq) values (?, ?, ?, ?, ?, ?, ?, nextval('evidence_seq_seq')) on conflict do nothing", charges);
            jdbc.batchUpdate("update counter_reservation set state = 'SETTLED', settled_micros = ?, evidence_seq = currval('evidence_seq_seq'),"
                    + " apply_state = 'OWED', updated_at = now() where counter_reservation_id = ? and state <> 'SETTLED'", updates);
        });
        settle.record(System.nanoTime() - t, java.util.concurrent.TimeUnit.NANOSECONDS);
    }
}
