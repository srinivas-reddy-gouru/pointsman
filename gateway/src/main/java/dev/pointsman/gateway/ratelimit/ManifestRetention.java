package dev.pointsman.gateway.ratelimit;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Slice S3: retention for the reservation manifest ({@code counter_reservation}, {@code usage_charges}), which grows
 * by about 1.3 GB per hour at the qualified rate (design section 8). The rule is an ELIGIBILITY WHITELIST, never
 * "old enough": a row leaves only when it is terminal AND nothing supported can still need it.
 *
 * <ul>
 *   <li>{@code REFUSED} and {@code RELEASED} rows: no settlement record references them, no charge hangs off them;
 *       eligible once their period ended {@code row-retention-days} ago.</li>
 *   <li>{@code SETTLED} rows whose {@code apply_state} says the adjustment is DONE ({@code LEGACY_APPLIED}: the
 *       pre-S4 Redis adjustment ran; {@code LEGACY_NONE}: nothing was ever reserved): eligible once their period ended
 *       {@code row-retention-days} ago - outside any live counter's window, so no recovery re-derives from their
 *       charges any more. A journal record that still names them replays as RETIRED with its ledger row intact
 *       (ReservationManifestTest) - the record's own period end proves the retirement - so a retained journal cannot
 *       be stranded by this; a record whose rows are gone WITHOUT that proof is EVIDENCE_HELD and never acknowledged.</li>
 *   <li>{@code SETTLED} rows of the transaction-first mode whose owed adjustment is DONE ({@code APPLIED}: applied,
 *       found already applied, or nothing owed; {@code VOID}: a recovery's inclusions already hold it): eligible on
 *       the same horizon. Until 24 September 2026 they were not on this list, so in the mode the v1 profile runs the
 *       tables grew without bound and every finished row was counted as unresolved (v1 qualification Q02.13).</li>
 *   <li>Everything else stays, whatever its age: {@code PREPARED}, {@code ADMITTED}, {@code UNKNOWN} (unresolved
 *       reservations, recovery's input); {@code SETTLED} with {@code LEGACY_UNKNOWN}, {@code LEGACY_NOT_APPLIED} or
 *       {@code LEGACY_FENCED} (an adjustment that did not demonstrably happen: the charge is the evidence a recovery
 *       or an operator re-derives from); and any {@code OWED}, {@code APPLYING} or {@code PRESERVED} state a later
 *       slice writes (unfinished work). These are counted as {@code unresolved_past_horizon}, never deleted.</li>
 * </ul>
 *
 * <p>The horizon is {@code period_end + row-retention-days} (35 by default; design section 8), not the settlement
 * time. Deletes run in bounded batches, each its own short transaction, the batch's rows locked with
 * {@code SKIP LOCKED} so a settlement holding a row's lock (the delivery transaction locks its rows first) is never
 * waited on or interleaved with; the charges of a batch go with their rows in the same transaction. One instance
 * runs the nightly pass (the shared job lock); the pass is idempotent and a missed night costs storage, never
 * correctness.
 */
@Component
public class ManifestRetention {

    private static final Logger log = LoggerFactory.getLogger(ManifestRetention.class);

    /** Terminal AND unreferenced: the only rows this class may delete. A whitelist, so a state nobody has heard of
     *  is retained by construction. Public because RetentionService keeps a request's billing evidence (usage_events,
     *  provider_dispatches) while any of its reservations is NOT in this set: one owner of "terminal". */
    public static final String ELIGIBLE = "(state = 'REFUSED'"
            // a RELEASED row whose store release is pending or unresolved still describes a hold on a counter
            + " or (state = 'RELEASED' and (apply_status is null or (apply_status <> 'release_pending'"
            + " and apply_status not like 'reserve_unresolved:%')))"
            + " or (state = 'SETTLED' and apply_state in ('LEGACY_APPLIED', 'LEGACY_NONE', 'APPLIED', 'VOID')))";

    private final ReservationManifest manifest;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final int retentionDays;
    private final int batchSize;
    private final MeterRegistry meters;
    private final AtomicLong unresolvedPastHorizon = new AtomicLong();
    private final AtomicLong eligibleBacklog = new AtomicLong();
    private volatile dev.pointsman.gateway.config.SharedJobLock jobLock;

    public ManifestRetention(ReservationManifest manifest, ObjectProvider<JdbcTemplate> jdbc,
                             ObjectProvider<PlatformTransactionManager> txManager, MeterRegistry meters,
                             @Value("${pointsman.budget.manifest.row-retention-days:35}") int retentionDays,
                             @Value("${pointsman.budget.manifest.retention-batch-size:5000}") int batchSize) {
        if (retentionDays < 1) throw new IllegalStateException("pointsman.budget.manifest.row-retention-days must be positive");
        if (batchSize < 1) throw new IllegalStateException("pointsman.budget.manifest.retention-batch-size must be positive:"
                + " a batch of zero deletes nothing and the loop (repeat while the last batch was full) would never end");
        this.manifest = manifest;
        this.jdbc = jdbc.getIfAvailable();
        PlatformTransactionManager txm = txManager.getIfAvailable();
        this.tx = txm == null ? null : new TransactionTemplate(txm);
        this.retentionDays = retentionDays;
        this.batchSize = batchSize;
        this.meters = meters;
        meters.gauge("pointsman.budget.manifest.retention.unresolved_past_horizon", unresolvedPastHorizon);
        meters.gauge("pointsman.budget.manifest.retention.eligible_backlog", eligibleBacklog);
        meters.counter("pointsman.budget.manifest.retention.deleted", "table", "counter_reservation");
        meters.counter("pointsman.budget.manifest.retention.deleted", "table", "usage_charges");
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setJobLock(dev.pointsman.gateway.config.SharedJobLock jobLock) {
        this.jobLock = jobLock;
    }

    /** One instance, nightly, only with the manifest on. */
    @Scheduled(cron = "${pointsman.budget.manifest.retention-cron:0 50 3 * * *}")
    public void nightly() {
        if (!manifest.enabled()) return;
        Runnable body = () -> {
            try {
                Report report = purge(Instant.now());
                log.info("manifest retention: deleted {} reservation row(s) and {} charge(s) past period_end + {} days;"
                                + " {} unresolved row(s) past the horizon are kept (recovery's input, never aged out)",
                        report.reservations(), report.charges(), retentionDays, report.unresolvedPastHorizon());
            } catch (RuntimeException e) {
                log.warn("manifest retention failed (maintenance; the next night retries): {}", e.toString());
            }
        };
        dev.pointsman.gateway.config.SharedJobLock lock = jobLock;
        if (lock == null) body.run();
        else lock.runExclusively("manifest-retention", body);
    }

    public record Report(long reservations, long charges, long unresolvedPastHorizon) { }

    /** One pass at {@code now} (a parameter: the deterministic seam). Loops bounded batches until one comes back short. */
    public Report purge(Instant now) {
        if (jdbc == null || tx == null) return new Report(0, 0, 0);
        Timestamp horizon = Timestamp.from(now.minus(Duration.ofDays(retentionDays)));
        long reservations = 0;
        long charges = 0;
        while (true) {
            long[] batch = tx.execute(status -> {
                List<UUID> ids = jdbc.queryForList("select counter_reservation_id from counter_reservation where " + ELIGIBLE
                        + " and period_end < ? order by period_end limit ? for update skip locked", UUID.class, horizon, batchSize);
                if (ids.isEmpty()) return new long[] {0, 0};
                String in = String.join(", ", java.util.Collections.nCopies(ids.size(), "?"));
                Object[] args = ids.toArray();
                long c = jdbc.update("delete from usage_charges where counter_reservation_id in (" + in + ")", args);
                long r = jdbc.update("delete from counter_reservation where counter_reservation_id in (" + in + ")", args);
                return new long[] {r, c};
            });
            reservations += batch[0];
            charges += batch[1];
            if (batch[0] < batchSize) break;
        }
        meters.counter("pointsman.budget.manifest.retention.deleted", "table", "counter_reservation").increment(reservations);
        meters.counter("pointsman.budget.manifest.retention.deleted", "table", "usage_charges").increment(charges);
        Long unresolved = jdbc.queryForObject("select count(*) from counter_reservation where not " + ELIGIBLE
                + " and period_end < ? and instance_id <> 'seed'", Long.class, horizon);
        unresolvedPastHorizon.set(unresolved == null ? 0 : unresolved);
        Long backlog = jdbc.queryForObject("select count(*) from counter_reservation where " + ELIGIBLE + " and period_end < ?", Long.class, horizon);
        eligibleBacklog.set(backlog == null ? 0 : backlog);
        return new Report(reservations, charges, unresolvedPastHorizon.get());
    }
}
