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
public class ReservationManifest implements dev.pointsman.gateway.tenancy.SettlementDelivery {

    private static final Logger log = LoggerFactory.getLogger(ReservationManifest.class);

    /** One cost counter's reservation, as the engine knows it before the reserve script runs. */
    public record Entry(UUID counterReservationId, String counterKey, UUID ruleId, String bucketId,
                        Instant periodStart, Instant periodEnd, long reservedMicros, long upperBoundMicros, long generation) { }

    /** The row states the engine records; PREPARED is the row's birth, SETTLED is written by settle(). */
    public enum Transition { PREPARED, ADMITTED, REFUSED, UNKNOWN, RELEASED, SETTLED }

    private final boolean enabled;
    /** Retention's horizon (ManifestRetention reads the same setting): a record whose period ended this many days
     *  ago may find its rows retired; a younger record whose rows are gone is unexplained absence. */
    private final int retentionDays;
    /** Slice S4b: the settlement transaction writes the owed adjustment (OWED, with the operation's identity) and
     *  the Redis adjustment runs AFTER it, by the applier; off, the legacy adjustment runs first (LEGACY_*). */
    private final boolean transactionFirst;
    private final long dedupeLifetimeMs;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final String instanceId;
    private final Timer prepare, transition, settle;

    @org.springframework.beans.factory.annotation.Autowired   // two constructors: this one is Spring's
    public ReservationManifest(@Value("${pointsman.budget.manifest.enabled:false}") boolean enabled,
                               ObjectProvider<JdbcTemplate> jdbc,
                               ObjectProvider<org.springframework.transaction.PlatformTransactionManager> txManager,
                               MeterRegistry meters,
                               @Value("${pointsman.usage.journal-directory:}") String journalDirectory,
                               @Value("${pointsman.budget.manifest.row-retention-days:35}") int retentionDays,
                               @Value("${pointsman.budget.reconcile.transaction-first:false}") boolean transactionFirst,
                               @Value("${pointsman.budget.reconcile.dedupe-lifetime-ms:3600000}") long dedupeLifetimeMs) {
        this.retentionDays = retentionDays;
        if (transactionFirst && !enabled) {
            throw new IllegalStateException("pointsman.budget.reconcile.transaction-first=true requires the reservation"
                    + " manifest (pointsman.budget.manifest.enabled): the settlement transaction is what carries the owed"
                    + " adjustment");
        }
        this.transactionFirst = transactionFirst;
        this.dedupeLifetimeMs = dedupeLifetimeMs;
        if (enabled && (journalDirectory == null || journalDirectory.isBlank())) {
            // Slice S3: the journal's settled record is what replays a settlement whose transaction rolled back or
            // whose acknowledgement was lost. Without it a failed delivery would leave an ADMITTED reservation with
            // no durable settlement anywhere - refused at boot rather than discovered at the first outage.
            throw new IllegalStateException("pointsman.budget.manifest.enabled=true requires the durable usage journal"
                    + " (pointsman.usage.journal-directory): the settled record is the durable settlement intent that"
                    + " replays a failed delivery; refusing to boot with the manifest on and the journal off");
        }
        this.enabled = enabled && jdbc.getIfAvailable() != null && txManager.getIfAvailable() != null;
        this.jdbc = enabled ? jdbc.getIfAvailable() : null;
        this.tx = this.enabled ? new TransactionTemplate(txManager.getIfAvailable()) : null;
        this.instanceId = System.getenv().getOrDefault("HOSTNAME", "gateway") + ":" + ProcessHandle.current().pid();
        this.prepare = timer(meters, "prepare");
        this.transition = timer(meters, "transition");
        this.settle = timer(meters, "settle");
        if (this.enabled) {
            createTables();
            log.info("Reservation manifest ENABLED (pointsman.budget.manifest.enabled): every cost reservation writes"
                    + " counter_reservation rows in line with admission and usage_charges rows at settlement; with the"
                    + " reconcile applier and transaction-first settlement they carry each owed counter adjustment"
                    + " durably (recovery slices S3-S6). Recovery after a counter-store loss remains a manual attestation.");
        }
    }

    /** For tests and doubles: an instance that records nothing and is not enabled. */
    protected ReservationManifest(MeterRegistry meters) {
        this.enabled = false;
        this.retentionDays = 35;
        this.transactionFirst = false;
        this.dedupeLifetimeMs = 3_600_000L;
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

    /** Slice S4b: whether settlements defer their Redis adjustment to the applier (OWED rows) instead of running it first. */
    public boolean transactionFirst() {
        return transactionFirst;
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
        jdbc.execute("create index if not exists idx_cr_period_end on counter_reservation(period_end)");   // retention's horizon
        // Slice S4a: the operation's fixed identity parameters and the applier's claim (design 5, revision 4: every
        // identity parameter is fixed when the operation is created and stored with it).
        for (String column : new String[] {"op_created_ms bigint", "op_lifetime_ms bigint", "op_bucket_ms bigint",
                "apply_delta_micros bigint", "apply_owner text", "apply_claimed_at timestamptz", "apply_attempts int not null default 0"}) {
            jdbc.execute("alter table counter_reservation add column if not exists " + column);
        }
        jdbc.execute("create index if not exists idx_cr_apply_pending on counter_reservation(apply_state) where apply_state in ('OWED', 'APPLYING', 'PRESERVED')");
        // The resolver's unresolved gauge and the evidence report's list of unresolved reservations read only these rows;
        // the resolver alone writes the prefix, after the request path is done with the row, so this costs the request
        // path nothing.
        jdbc.execute("create index if not exists idx_cr_reserve_unresolved on counter_reservation(counter_key)"
                + " where apply_status like 'reserve_unresolved:%'");
        // Slice S5 (manual-recovery scope): the reservations a recovery's balances were built from (design 6, 4.5).
        // An ATTESTATION writes none - it covers nothing by construction - so an owed operation of an older generation
        // meeting an attested generation is PRESERVED, never re-applied or voided on the strength of a number.
        jdbc.execute("create table if not exists recovery_inclusions (recovery_id uuid not null, counter_reservation_id uuid not null,"
                + " counter_key text not null, bucket_id text not null, basis text not null, included_micros bigint not null,"
                + " evidence_seq_at_inclusion bigint, primary key (recovery_id, counter_reservation_id))");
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
        // A RELEASED row is the release's durable INTENT, written before the counter moves (v1 qualification gate 2,
        // 25 September 2026): release_pending until releaseOutcome records what the store did. A release whose store
        // call then fails stays findable, and ReservationResolver finishes it through the reservation's marker.
        tx.executeWithoutResult(status -> jdbc.update(
                "update counter_reservation set state = ?, generation = ?, apply_status = case when ? = 'RELEASED'"
                        + " then '" + RELEASE_PENDING + "' else apply_status end, updated_at = now() where counter_reservation_id = any(?)",
                to.name(), generation, to.name(), ids.toArray(UUID[]::new)));
        transition.record(System.nanoTime() - t, java.util.concurrent.TimeUnit.NANOSECONDS);
    }

    /** The apply_status of a RELEASED row whose store release has not been confirmed. */
    public static final String RELEASE_PENDING = "release_pending";

    /** What the store did with a pending release: recorded once, on rows still pending, never over another outcome. */
    public void releaseOutcome(List<UUID> ids, String outcome) {
        if (!enabled || ids.isEmpty()) return;
        jdbc.update("update counter_reservation set apply_status = ?, updated_at = now() where counter_reservation_id = any(?)"
                + " and state = 'RELEASED' and apply_status = '" + RELEASE_PENDING + "'", outcome, ids.toArray(UUID[]::new));
    }

    // ── Slice S3: the delivery transaction (SettlementDelivery) ───────────────────────────────────────────────────

    /**
     * S1, from a journaled settled record: the ledger row when absent, the charges and the SETTLED transition, ONE
     * transaction, idempotent on the row's event id (the request id for every identified request). The reservation
     * rows are locked first, so a live delivery and a replay of the same record serialize instead of racing; the
     * trust row is shared-locked so a recovery cannot change generation underneath. Anything that disagrees with
     * what is already there - a row with other amounts, a charge with other micros, a reservation that is REFUSED or
     * RELEASED - is a {@link SettlementConflictException}: nothing is overwritten, the transaction rolls back, the
     * record stays for a person. The rows' {@code apply_state} becomes {@code LEGACY_<outcome>} from the reservation
     * block: what the pre-S4 Redis adjustment actually did, and NEVER an OWED operation a replay may re-apply.
     */
    @Override
    public Result deliver(dev.pointsman.gateway.tenancy.UsageEvent event, dev.pointsman.gateway.tenancy.UsageEventRepository ledger) {
        if (!enabled) throw new IllegalStateException("the manifest is not enabled");
        if (event.getSettlement() == null) throw new IllegalArgumentException("the record carries no reservation block");
        return settleOnce(event, event.getEventId(), dev.pointsman.gateway.tenancy.SettlementReservation.micros(event.getCostUsd()),
                event.getSettlement(), ledger);
    }

    private Result settleOnce(dev.pointsman.gateway.tenancy.UsageEvent event, UUID eventId, long micros,
                              dev.pointsman.gateway.tenancy.SettlementReservation settlement,
                              dev.pointsman.gateway.tenancy.UsageEventRepository ledger) {
        long t = System.nanoTime();
        Result result = tx.execute(status -> {
            List<UUID> ids = settlement.ids();
            java.util.Map<UUID, java.util.Map<String, Object>> rows = new java.util.HashMap<>();
            if (!ids.isEmpty()) {
                String in = String.join(", ", java.util.Collections.nCopies(ids.size(), "?"));
                for (java.util.Map<String, Object> r : jdbc.queryForList("select counter_reservation_id, state, settled_micros"
                        + " from counter_reservation where counter_reservation_id in (" + in + ") for update", ids.toArray())) {
                    rows.put((UUID) r.get("counter_reservation_id"), r);
                }
            }
            jdbc.queryForList("select generation from budget_trust where tag = ? for share", Long.class, settlement.tag);
            if (event != null) {
                if (!ledger.existsByEventId(eventId)) {
                    ledger.saveAndFlush(event);
                } else {
                    java.util.Map<String, Object> existing = jdbc.queryForMap(
                            "select cost_usd, total_tokens from usage_events where event_id = ?", eventId);
                    java.math.BigDecimal cost = (java.math.BigDecimal) existing.get("cost_usd");
                    Number tokens = (Number) existing.get("total_tokens");
                    if (cost == null || event.getCostUsd() == null || cost.compareTo(event.getCostUsd()) != 0
                            || tokens.intValue() != event.getTotalTokens()) {
                        throw new SettlementConflictException("event " + eventId + " already exists with cost " + cost
                                + " and " + tokens + " tokens; the record says " + event.getCostUsd() + " and "
                                + event.getTotalTokens() + " - not overwritten");
                    }
                }
            }
            if (rows.isEmpty()) {
                // Absence is proven retirement only when retention COULD have removed the rows: every counter's period
                // ended more than the retention horizon ago (the record carries its own period ends). Otherwise the
                // rows were lost some other way - a database restored to before PREPARE - and this record is the only
                // evidence of those counters: it is held, never acknowledged (review of slice S3, P1).
                long youngestPeriodEnd = Long.MIN_VALUE;
                for (dev.pointsman.gateway.tenancy.SettlementReservation.Counter c : settlement.counters) {
                    youngestPeriodEnd = Math.max(youngestPeriodEnd, c.periodEndMs);
                }
                long horizon = System.currentTimeMillis() - retentionDays * 86_400_000L;
                return youngestPeriodEnd < horizon ? Result.RETIRED : Result.EVIDENCE_HELD;
            }
            // The reservation locks and trust share-lock remain held through commit. Validate
            // every sibling before batching writes; a conflict still rolls back the ledger too.
            List<Object[]> charges = new ArrayList<>(settlement.counters.size());
            for (dev.pointsman.gateway.tenancy.SettlementReservation.Counter c : settlement.counters) {
                java.util.Map<String, Object> r = rows.get(c.counterReservationId);
                if (r == null) {
                    throw new SettlementConflictException("reservation " + c.counterReservationId + " of event " + eventId
                            + " is missing while its siblings exist - never settled by halves");
                }
                String state = (String) r.get("state");
                if ("SETTLED".equals(state)) {
                    Number settled = (Number) r.get("settled_micros");
                    if (settled == null || settled.longValue() != micros) {
                        throw new SettlementConflictException("reservation " + c.counterReservationId + " is SETTLED at "
                                + settled + " micros; the record says " + micros);
                    }
                } else if (!"ADMITTED".equals(state)) {
                    throw new SettlementConflictException("reservation " + c.counterReservationId + " is " + state
                            + ", not ADMITTED: a settlement record cannot settle it");
                }
                charges.add(new Object[] {eventId, c.counterReservationId, c.counterKey, c.ruleId, c.bucketId, micros, c.generation});
            }
            jdbc.batchUpdate("insert into usage_charges (event_id, counter_reservation_id, counter_key, rule_id, bucket_id, micros,"
                    + " generation, evidence_seq) values (?, ?, ?, ?, ?, ?, ?, nextval('evidence_seq_seq')) on conflict do nothing", charges);
            java.util.Map<UUID, Long> chargedMicros = new java.util.HashMap<>();
            for (var charge : jdbc.queryForList("select counter_reservation_id, micros from usage_charges"
                    + " where event_id = ? and counter_reservation_id = any(?)", eventId, ids.toArray(UUID[]::new))) {
                chargedMicros.put((UUID) charge.get("counter_reservation_id"), ((Number) charge.get("micros")).longValue());
            }
            List<Object[]> deferred = new ArrayList<>();
            List<Object[]> legacy = new ArrayList<>();
            for (dev.pointsman.gateway.tenancy.SettlementReservation.Counter c : settlement.counters) {
                Long charged = chargedMicros.get(c.counterReservationId);
                if (charged == null || charged != micros) {
                    throw new SettlementConflictException("charge for reservation " + c.counterReservationId + " of event "
                            + eventId + " exists at " + charged + " micros; the record says " + micros);
                }
                if ("DEFERRED".equals(c.legacyAdjustment)) {
                    // Slice S4b: the adjustment is OWED to the applier, with the operation's identity fixed HERE, in
                    // the settlement transaction (design 5, revision 4: created time, lifetime and bucket width are
                    // the operation's, never the caller's configuration at apply time). No delta: nothing is owed.
                    long delta = micros - c.reservedMicros;
                    deferred.add(new Object[] {micros, eventId, c.counterReservationId, delta == 0 ? "APPLIED" : "OWED",
                            delta == 0 ? "no_delta" : null, delta, System.currentTimeMillis(), dedupeLifetimeMs,
                            dedupeLifetimeMs, c.counterReservationId});
                    continue;
                }
                String applyState = "LEGACY_" + (c.legacyAdjustment == null ? "NONE" : c.legacyAdjustment);
                legacy.add(new Object[] {micros, eventId, c.counterReservationId, applyState, c.counterReservationId});
            }
            boolean changed = false;
            if (!deferred.isEmpty()) {
                for (int count : jdbc.batchUpdate("update counter_reservation set state = 'SETTLED', settled_micros = ?,"
                        + " evidence_seq = (select evidence_seq from usage_charges where event_id = ? and counter_reservation_id = ?),"
                        + " apply_state = ?, apply_status = ?, apply_delta_micros = ?, op_created_ms = ?, op_lifetime_ms = ?,"
                        + " op_bucket_ms = ?, updated_at = now() where counter_reservation_id = ? and state <> 'SETTLED'", deferred)) {
                    changed |= count > 0 || count == java.sql.Statement.SUCCESS_NO_INFO;
                }
            }
            if (!legacy.isEmpty()) {
                for (int count : jdbc.batchUpdate("update counter_reservation set state = 'SETTLED', settled_micros = ?,"
                        + " evidence_seq = (select evidence_seq from usage_charges where event_id = ? and counter_reservation_id = ?),"
                        + " apply_state = ?, updated_at = now() where counter_reservation_id = ? and state <> 'SETTLED'", legacy)) {
                    changed |= count > 0 || count == java.sql.Statement.SUCCESS_NO_INFO;
                }
            }
            return changed ? Result.SETTLED : Result.ALREADY_SETTLED;
        });
        settle.record(System.nanoTime() - t, java.util.concurrent.TimeUnit.NANOSECONDS);
        return result;
    }
}
