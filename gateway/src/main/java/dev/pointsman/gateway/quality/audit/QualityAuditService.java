package dev.pointsman.gateway.quality.audit;

import dev.pointsman.gateway.quality.QualityEvidenceService;
import dev.pointsman.gateway.quality.QualityProperties;
import dev.pointsman.gateway.quality.judge.EvidencePayload;
import dev.pointsman.gateway.quality.judge.QualityJudgeService;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.random.RandomGenerator;

/**
 * The AUDIT lane: a fixed share of quality-guarded responses is selected for assessment at serve time, independent of
 * how the answer turned out (the outcome does not exist yet), and every selection is accounted for to the end.
 *
 * <h2>Bounded, and never on the request path</h2>
 * {@link #select} is a random draw and a non-blocking {@code offer} onto a bounded queue. A full queue DROPS the
 * selection, counts it, and tallies it per profile-hour (so a sealed cohort over that window is known to be
 * incomplete). Workers - a fixed number of virtual threads - persist the job, optionally run the judge, and record
 * its verdict as PROXY evidence only. A slow database or judge slows the workers, never a request.
 *
 * <h2>What can go missing, and how it shows</h2>
 * Dropped (queue full): tallied. Judge failed, timed out, abstained or answered malformed: the job says so.
 * Interrupted by a restart: FAILED on the next start. No label within the receipt window: EXPIRED. A selection that
 * was queued but not yet persisted when the process DIED is lost - the one gap this design does not close; a graceful
 * shutdown drains the queue as SELECTED jobs instead. Nominal inclusion probability is recorded per job; it is the
 * probability of SELECTION, never of a label having been obtained.
 */
public class QualityAuditService {

    private static final Logger log = LoggerFactory.getLogger(QualityAuditService.class);

    /** What a worker needs; built at serve time from the decision's constraint and the served attempt. */
    public record Ticket(UUID jobId, UUID orgId, String decisionId, String profileId, Long policyVersion,
                         String servedModel, double inclusionProbability, Instant selectedAt, String rubricId,
                         String rubricVersion, String servingKey, EvidencePayload payload,
                         String servedRegistryDigest, String servingPipeline) {
    }

    private final QualityProperties.Audit audit;
    private final String judgeIdentity;
    private final long receiptTtlHours;
    private final QualityAuditJobRepository jobs;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final QualityJudgeService judge;
    private final QualityEvidenceService evidence;
    private final MeterRegistry meters;
    private final Supplier<Instant> clock;
    private final Supplier<RandomGenerator> rng;
    private final BlockingQueue<Ticket> queue;
    private final AtomicLong dropped = new AtomicLong();
    private final Map<String, AtomicLong> pendingDrops = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private final List<Thread> workers = new ArrayList<>();

    public QualityAuditService(QualityProperties props, QualityAuditJobRepository jobs, JdbcTemplate jdbc,
                               TransactionTemplate tx, QualityJudgeService judge, QualityEvidenceService evidence,
                               MeterRegistry meters, Supplier<Instant> clock, Supplier<RandomGenerator> rng) {
        this.audit = props.audit();
        this.judgeIdentity = props.judge().provider() + "/" + props.judge().model();
        this.receiptTtlHours = props.receiptTtlHours();
        this.jobs = jobs;
        this.jdbc = jdbc;
        this.tx = tx;
        this.judge = judge;
        this.evidence = evidence;
        this.meters = meters;
        this.clock = clock;
        this.rng = rng;
        this.queue = new ArrayBlockingQueue<>(audit.queueSize());
        io.micrometer.core.instrument.Gauge.builder("pointsman.quality.audit.queue.depth", queue, BlockingQueue::size)
                .register(meters);
    }

    public boolean enabled() {
        return audit.enabled() && audit.sampleRate() > 0;
    }

    /** Whether the judge would be given content: only then is a payload worth capturing at all. */
    public boolean wantsPayload() {
        return judge != null && judge.active();
    }

    /**
     * The serve-time draw. Empty = not selected (or the lane is off). Present = selected AND queued; the value is the
     * inclusion probability to disclose. Never blocks.
     */
    public Optional<Double> select(Supplier<Ticket> ticket) {
        if (!enabled() || rng.get().nextDouble() >= audit.sampleRate()) {
            return Optional.empty();
        }
        Ticket built = ticket.get();
        if (built == null) {
            return Optional.empty();
        }
        // The lane, not the caller, states the inclusion probability: it is the probability this lane used.
        Ticket t = new Ticket(built.jobId(), built.orgId(), built.decisionId(), built.profileId(), built.policyVersion(),
                built.servedModel(), audit.sampleRate(), built.selectedAt(), built.rubricId(), built.rubricVersion(),
                built.servingKey(), built.payload(), built.servedRegistryDigest(), built.servingPipeline());
        if (!queue.offer(t)) {
            dropped.incrementAndGet();
            pendingDrops.computeIfAbsent(t.profileId() + "|" + t.selectedAt().truncatedTo(ChronoUnit.HOURS), k -> new AtomicLong())
                    .incrementAndGet();
            meters.counter("pointsman.quality.audit", "stage", "dropped").increment();
            return Optional.empty();
        }
        meters.counter("pointsman.quality.audit", "stage", "selected").increment();
        return Optional.of(audit.sampleRate());
    }

    public long droppedSinceStart() {
        return dropped.get();
    }

    public int queued() {
        return queue.size();
    }

    // ── lifecycle ──────────────────────────────────────────────────────────────

    public void start() {
        if (!audit.enabled() || !running.compareAndSet(false, true)) {
            return;
        }
        recoverInterrupted();
        for (int i = 0; i < audit.workers(); i++) {
            Thread w = Thread.ofVirtual().name("quality-audit-" + i).unstarted(this::work);
            workers.add(w);
            w.start();
        }
    }

    /** Graceful shutdown: stop the workers, then persist whatever is still queued as SELECTED (no judge). */
    public void stop() {
        if (!running.compareAndSet(true, false)) {
            return;
        }
        workers.forEach(Thread::interrupt);
        for (Thread w : workers) {
            try {
                w.join(Duration.ofSeconds(5));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        List<Ticket> rest = new ArrayList<>();
        queue.drainTo(rest);
        rest.forEach(t -> persist(t, QualityAuditJob.Status.SELECTED, "drained_at_shutdown"));
        flushDrops();
    }

    private void work() {
        while (running.get()) {
            Ticket t;
            try {
                t = queue.poll(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (t == null) {
                continue;
            }
            try {
                process(t);
            } catch (RuntimeException e) {
                meters.counter("pointsman.quality.audit", "stage", "worker_error").increment();
                log.warn("[quality-audit] job {} could not be processed: {}", t.jobId(), e.toString());
            }
        }
    }

    /** One job: persist, then (judge active and content present) assess within the retry bound. A worker's step;
     *  public so the step can be exercised without starting threads. */
    public void process(Ticket t) {
        if (judge == null || !judge.active() || t.payload() == null) {
            persist(t, QualityAuditJob.Status.SELECTED, judge != null && judge.active() ? "no_payload" : "awaiting_validator");
            return;
        }
        persist(t, QualityAuditJob.Status.ADMITTED, null);
        QualityJudgeService.Outcome o = null;
        for (int attempt = 0; attempt <= audit.retryAttempts(); attempt++) {
            o = judge.assess(t.payload());
            if (o.status() != QualityJudgeService.Status.FAILED && o.status() != QualityJudgeService.Status.TIMED_OUT) {
                break;
            }
        }
        QualityJudgeService.Outcome fin = o;
        switch (fin.status()) {
            case COMPLETED -> {
                evidence.recordJudgeProxy(t.orgId(), t.decisionId(), t.servedModel(), t.profileId(), t.policyVersion(),
                        t.servingKey(), t.rubricId(), t.rubricVersion(), fin.verdict().outcome(), fin.verdict().severe(),
                        t.jobId().toString(), t.inclusionProbability(), judgeIdentity);
                transition(t.jobId(), QualityAuditJob.Status.COMPLETED, "judge_proxy");
            }
            case ABSTAINED, MALFORMED -> transition(t.jobId(), QualityAuditJob.Status.UNGRADED, fin.status().name().toLowerCase(java.util.Locale.ROOT));
            case FAILED, TIMED_OUT -> transition(t.jobId(), QualityAuditJob.Status.FAILED, fin.detail());
            default -> transition(t.jobId(), QualityAuditJob.Status.SELECTED, fin.status().name().toLowerCase(java.util.Locale.ROOT));
        }
        meters.counter("pointsman.quality.audit", "stage", fin.status().name().toLowerCase(java.util.Locale.ROOT)).increment();
    }

    private void persist(Ticket t, QualityAuditJob.Status status, String reason) {
        tx.executeWithoutResult(s -> {
            QualityAuditJob job = new QualityAuditJob(t.jobId(), t.orgId(), t.decisionId(), t.profileId(), t.policyVersion(),
                    t.servedModel(), t.inclusionProbability(), t.selectedAt(), t.servedRegistryDigest(), t.servingPipeline());
            if (status != QualityAuditJob.Status.SELECTED || reason != null) {
                job.transition(status, reason, clock.get());
            }
            jobs.save(job);
        });
    }

    private void transition(UUID id, QualityAuditJob.Status status, String reason) {
        tx.executeWithoutResult(s -> jobs.findById(id).ifPresent(j -> {
            j.transition(status, reason, clock.get());
            jobs.save(j);
        }));
    }

    // ── housekeeping (scheduled) ────────────────────────────────────────────────

    /** Upserts the per-profile-hour drop tallies (bounded: one row per profile-hour). */
    public void flushDrops() {
        for (var e : pendingDrops.entrySet()) {
            long n = e.getValue().getAndSet(0);
            if (n == 0) {
                continue;
            }
            String[] k = e.getKey().split("\\|", 2);
            Timestamp hour = Timestamp.from(Instant.parse(k[1]));
            tx.executeWithoutResult(s -> {
                int updated = jdbc.update("UPDATE quality_audit_drops SET dropped = dropped + ? WHERE profile_id = ? "
                        + "AND hour_start = ?", n, k[0], hour);
                if (updated == 0) {
                    jdbc.update("INSERT INTO quality_audit_drops (profile_id, hour_start, dropped) VALUES (?, ?, ?)",
                            k[0], hour, n);
                }
            });
        }
    }

    /** Selections with no label inside the receipt window are EXPIRED (they can no longer receive evidence). */
    public int expire() {
        Instant now = clock.get();
        Integer n = tx.execute(s -> jobs.bulkTransition(EnumSet.of(QualityAuditJob.Status.SELECTED),
                QualityAuditJob.Status.EXPIRED, "no_label_within_receipt_window", now.minus(Duration.ofHours(receiptTtlHours)), now));
        return n == null ? 0 : n;
    }

    /** A judge call in flight when the process stopped did not finish: FAILED, visibly. */
    public int recoverInterrupted() {
        Instant now = clock.get();
        Integer n = tx.execute(s -> jobs.bulkTransition(EnumSet.of(QualityAuditJob.Status.ADMITTED),
                QualityAuditJob.Status.FAILED, "interrupted_by_restart", now.plusSeconds(1), now));
        return n == null ? 0 : n;
    }

    public int purge() {
        Instant cutoff = clock.get().minus(Duration.ofDays(audit.retentionDays()));
        Integer n = tx.execute(s -> jobs.purge(EnumSet.of(QualityAuditJob.Status.COMPLETED, QualityAuditJob.Status.UNGRADED,
                QualityAuditJob.Status.FAILED, QualityAuditJob.Status.EXPIRED), cutoff));
        return n == null ? 0 : n;
    }
}
