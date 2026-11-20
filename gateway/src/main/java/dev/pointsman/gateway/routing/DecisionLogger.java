package dev.pointsman.gateway.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.pointsman.gateway.routing.bandit.BanditParameters;
import dev.pointsman.gateway.routing.bandit.BanditStrategy;
import dev.pointsman.gateway.routing.bandit.ThompsonSampling.Beta;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RoutingDecision;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The R2 propensity log writer (docs/project/research/bandit-routing-research.md §R2): every routing decision
 * becomes a (context, action, propensity, reward) row in {@code decision_log}, written OFF the
 * hot path through the 1d bounded-writer discipline — the decision path only ever {@code offer}s
 * (no JDBC, no blocking; acceptance (4) is structural), one virtual-thread consumer persists,
 * overflow drops are counted, depth is gauged.
 *
 * <h2>Propensity rules (per the R2 authority)</h2>
 * <ul>
 *   <li>weighted-random → the chosen arm's normalized weight (exactly known, recomputed from the
 *       logged candidate set);</li>
 *   <li>random → 1/n;</li>
 *   <li>Thompson posterior-provenance → propensity NULL, the decision-time α/β snapshot per
 *       candidate is logged instead (+ params version), and since the September 2026 review
 *       (F08) the context column carries the versioned DECISION RECORD: the eligible candidates
 *       in order, each one's selection multiplier (the deprecation weight the draw was
 *       multiplied by), the exploration floor in force, the sampler version, the parameter
 *       snapshot id and the decision-time feature vector with its schema. With the multipliers
 *       logged the reconstruction in {@code policy_service/ope.py} is exact to any precision
 *       (before, it reconstructed the unweighted argmax: 0.50 where the true probability was
 *       0.25); zero hot-path cost (preferred by the authority over online Monte Carlo);</li>
 *   <li>exploration-floor provenance → exactly 1/n: the pick ignored the posteriors;</li>
 *   <li>Thompson uniform_prior-provenance → exactly 1/n when every multiplier is 1 (posteriors
 *       logged as the implied Beta(1,1)); with a deprecated candidate the draw is weighted and
 *       the propensity is NULL, reconstructable from the implied priors and the logged
 *       multipliers, rather than the 1/n it is not;</li>
 *   <li>every deterministic-given-state strategy (priority, round-robin, latency, least-busy,
 *       cost, family-preference, …) → 1.0. Honestly noted: deterministic policies produce no
 *       counterfactual signal for OPE — an argument for stochastic defaults.</li>
 * </ul>
 *
 * <p>Sampling (`pointsman.decision-log.sample-rate`, default 1.0) is an UNBIASED random gate —
 * a random sample, never a filtered one, so propensity-logged sampling stays valid; sampled-out
 * decisions are counted. Retention is owned by {@link dev.pointsman.gateway.retention.RetentionService}
 * (retention-a — one deleter per table; `pointsman.decision-log.retention-days` lives on as its operator cap).
 * Reward columns are filled by the 1d reward path via {@link #recordReward}/{@link #recordFeedback}
 * (updates for sampled-out or pruned rows match nothing — harmless by design).
 */
@Component
public class DecisionLogger implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(DecisionLogger.class);

    private sealed interface Op {
        record Insert(DecisionLogEntry entry) implements Op { }
        record RewardUpdate(String decisionId, double reward, Long latencyMs, Double costUsd,
                            String componentsJson, String servedArm) implements Op { }
        record FeedbackProjection(String decisionId, Double score, long revision, boolean withdrawn,
                                  String operation) implements Op { }
    }

    private final DecisionLogRepository repository;
    private final ObjectMapper objectMapper;
    private final double sampleRate;
    private final long drainTimeoutMs;

    private final ArrayBlockingQueue<Op> queue;
    private final Thread consumer;
    private volatile boolean running = true;
    private final AtomicLong enqueued = new AtomicLong();
    private final AtomicLong settled = new AtomicLong();

    private final MeterRegistry meters;
    private final Counter written;
    private final Counter sampledOut;

    public DecisionLogger(DecisionLogRepository repository, ObjectMapper objectMapper,
                          MeterRegistry meters,
                          @Value("${pointsman.decision-log.sample-rate:1.0}") double sampleRate,
                          @Value("${pointsman.decision-log.queue-size:2048}") int queueSize,
                          @Value("${pointsman.decision-log.drain-timeout-ms:5000}") long drainTimeoutMs) {
        this.repository = repository;
        this.objectMapper = objectMapper;
        this.meters = meters;
        this.sampleRate = sampleRate;
        this.drainTimeoutMs = drainTimeoutMs;
        this.queue = new ArrayBlockingQueue<>(queueSize);
        this.written = Counter.builder("gateway.decision_log.written")
                .description("Decision-log rows persisted").register(meters);
        this.sampledOut = Counter.builder("gateway.decision_log.sampled_out")
                .description("Decisions skipped by the unbiased sampling gate").register(meters);
        Gauge.builder("gateway.decision_log.queue.depth", queue::size)
                .description("Decision-log operations waiting for the writer (bounded)")
                .register(meters);
        this.consumer = Thread.ofVirtual().name("decision-log-writer").start(this::consumeLoop);
    }

    // ── Producers (offer-only: the decision path never touches JDBC) ─────────

    /** Logs a non-bandit strategy decision. Propensity per the strategy rules in the class doc. */
    public void logStatic(RoutingDecision decision, List<RouteCandidate> candidates) {
        if (sampledOut()) {
            return;
        }
        if (decision.constraint() != null) {
            // A constrained decision (quality-guarded) states its own propensity semantics: deterministic cost-first
            // logs 1.0; with exploration the marginal is unknown (null) and the record carries the branch, its
            // probability and the snapshot identity, so nothing downstream mistakes a branch probability for it.
            var record = decision.constraint().decisionRecord(decision);
            // a constraint may attribute its row to the request's tenant (the cost objective does), so the tenant's own
            // decision feed shows it; the task type then comes from the decision's own context
            String tenant = decision.constraint().loggedTenant();
            String taskType = tenant == null || decision.context() == null ? null : decision.context().taskType();
            offer(new Op.Insert(entry(decision.decisionId(), tenant, taskType, decision.strategy(),
                    decision.provenance(), decision.candidate().id(), candidates, record == null ? null : json(record),
                    decision.constraint().loggedPropensity(decision), null, null)));
            return;
        }
        double propensity = switch (decision.strategy()) {
            case "weighted-random" -> {
                int total = candidates.stream().mapToInt(RouteCandidate::weight).sum();
                yield total == 0 ? 1.0 / candidates.size()
                        : (double) decision.candidate().weight() / total;
            }
            case "random" -> 1.0 / candidates.size();
            default -> 1.0;   // deterministic given internal state — no counterfactual signal
        };
        offer(new Op.Insert(entry(decision.decisionId(), null, null, decision.strategy(),
                decision.provenance(), decision.candidate().id(), candidates, null,
                propensity, null, null)));
    }

    /**
     * Logs a bandit decision with the EXACT parameter snapshot it sampled from (race-free: the
     * strategy passes the object it used, not a re-read). Posterior provenance → α/β per
     * candidate + version, propensity NULL; uniform provenance → 1/n + implied Beta(1,1).
     */
    /** The decision-record shape (F08): the multipliers the draw was weighted with, the
     *  exploration floor in force and the decision-time context ride the context column. There
     *  is deliberately no shape without them: a record that assumed unit multipliers would log
     *  1/n for a weighted draw, the defect this slice removed. */
    public void logBandit(String decisionId, String samplingKey, List<RouteCandidate> candidates,
                          RouteCandidate chosen, String provenance, BanditParameters params,
                          Map<String, Double> selectionWeights, Double explorationFloor,
                          dev.pointsman.gateway.routing.strategy.DecisionContext context) {
        if (sampledOut()) {
            return;
        }
        // Parsed through the one seam: the tenant and task_type COLUMNS must stay clean of the
        // reward-composition tag (they are grouped and joined on), while the full tagged key rides
        // in the metadata below - which is what tells an offline reader which composition trained
        // the posteriors this row was sampled from.
        dev.pointsman.gateway.routing.bandit.SamplingKey parsed =
                dev.pointsman.gateway.routing.bandit.SamplingKey.parse(samplingKey);
        String tenant = parsed.tenant();
        String taskType = parsed.taskType();

        boolean posterior = BanditStrategy.PROVENANCE_POSTERIOR.equals(provenance);
        // Floor picks (R4) and uniform-prior picks are both uniform draws → propensity EXACTLY
        // 1/n; posterior draws log NULL propensity + the snapshot for offline reconstruction.
        // Floor rows still log the REAL snapshot when one exists — useful OPE context (the
        // mixture note in §R4), even though the pick ignored it.
        boolean snapshotAvailable = params != null && params.hasKey(samplingKey);
        Map<String, Beta> snapshot = new LinkedHashMap<>();
        for (RouteCandidate c : candidates) {
            snapshot.put(c.id(), snapshotAvailable ? params.betaFor(samplingKey, c.id()) : Beta.UNIFORM);
        }
        Long paramsVersion = snapshotAvailable ? params.version() : null;
        offer(new Op.Insert(entry(decisionId, tenant, taskType, BanditStrategy.NAME, provenance,
                chosen.id(), candidates,
                decisionRecord(samplingKey, candidates, selectionWeights, explorationFloor,
                        SAMPLER_THOMPSON, paramsVersion, context),
                loggedPropensity(provenance, candidates, selectionWeights),
                json(snapshot),
                paramsVersion)));
    }

    /** The sampler versions a decision record names; bump when the draw's arithmetic changes. */
    public static final String SAMPLER_THOMPSON = "thompson-v1";
    public static final String SAMPLER_LINTS = "lints-v1";
    /** The decision record's own version, in the context column's {@code v} field. 3 adds
     *  {@code learning_semantics} (accountable-learning contract, 17 Oct 2026): ts2 rows and ts1 rows are learned
     *  under different rules and an offline reader must never pool their rewards. */
    public static final int DECISION_RECORD_VERSION = 3;

    /**
     * The honest propensity: a posterior draw is NULL (reconstructed offline from the snapshot
     * and the multipliers); a floor pick is exactly 1/n (it ignored the posteriors); a cold-start
     * draw is 1/n only when every multiplier is 1, otherwise NULL, because a weighted argmax of
     * identical priors is not uniform and a logged 1/n would be wrong (the review's cold-start
     * note), while the implied Beta(1,1) plus the multipliers reconstruct it exactly.
     */
    static Double loggedPropensity(String provenance, List<RouteCandidate> candidates,
                                   Map<String, Double> selectionWeights) {
        if (BanditStrategy.PROVENANCE_POSTERIOR.equals(provenance)) {
            return null;
        }
        if (BanditStrategy.PROVENANCE_EXPLORATION_FLOOR.equals(provenance)) {
            return 1.0 / candidates.size();
        }
        boolean allUnit = selectionWeights == null
                || selectionWeights.values().stream().allMatch(w -> w != null && w == 1.0);
        return allUnit ? 1.0 / candidates.size() : null;
    }

    static Map<String, Double> unitWeights(List<RouteCandidate> candidates) {
        Map<String, Double> weights = new LinkedHashMap<>();
        for (RouteCandidate c : candidates) {
            weights.put(c.id(), 1.0);
        }
        return weights;
    }

    /**
     * The decision record (F08): everything an offline reader needs to reproduce the policy
     * that was deployed for this row, versioned so a later field change is a new {@code v}, not
     * a silent reinterpretation. Candidates in their ELIGIBLE ORDER, each one's selection
     * multiplier, the exploration floor in force (a Thompson row always has one, 0.0 when the
     * floor is disabled; a LinTS row has none and logs null), the sampler
     * version, the parameter snapshot id and the decision-time feature vector with its schema
     * (null for a decision that had none).
     */
    String decisionRecord(String samplingKey, List<RouteCandidate> candidates,
                          Map<String, Double> selectionWeights, Double explorationFloor,
                          String sampler, Long paramsVersion,
                          dev.pointsman.gateway.routing.strategy.DecisionContext context) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("v", DECISION_RECORD_VERSION);
        record.put("sampling_key", samplingKey);
        // the semantics the posteriors were trained under and this row's reward will be learned under: the key's tag
        record.put("learning_semantics",
                dev.pointsman.gateway.routing.bandit.SamplingKey.parse(samplingKey).ts2() ? "ts2" : "ts1");
        record.put("candidates", candidates.stream().map(RouteCandidate::id).toList());
        record.put("selection_weights", selectionWeights == null ? unitWeights(candidates) : selectionWeights);
        record.put("exploration_floor", explorationFloor);
        record.put("sampler", sampler);
        record.put("params_version", paramsVersion);
        if (context != null) {
            Map<String, Object> features = new LinkedHashMap<>();
            features.put("schema", context.schema());
            features.put("task_type", context.taskType());
            features.put("log_prompt_length", context.logPromptLength());
            features.put("x", context.x());
            record.put("features", features);
        } else {
            record.put("features", null);
        }
        return json(record);
    }

    /**
     * Logs a LinTS decision (R5): propensity NULL for posterior provenance, reconstructable
     * offline from the θ̂/chol snapshot ONLY together with the feature vector and the additive
     * penalty's multipliers, which the decision record carries since F08 (before it, the
     * snapshot alone could not reproduce the draw and {@code ope.py} had no LinTS path at all;
     * it now refuses such rows explicitly rather than answering with a Thompson-shaped number);
     * 1/n for a prior-only cold start with unit multipliers; the snapshot JSON self-describes
     * its sampler type in the posteriors column.
     */
    /** The decision-record shape (F08): the additive {@code ln(w)} penalty's multipliers and the
     *  exact feature vector the arm was sampled with ride the context column (no shape without
     *  them, for the reason given at {@link #logBandit}). */
    public void logLints(String decisionId, String samplingKey, List<RouteCandidate> candidates,
                         RouteCandidate chosen, String provenance, Map<String, Object> snapshot,
                         Long paramsVersion, Map<String, Double> selectionWeights,
                         dev.pointsman.gateway.routing.strategy.DecisionContext context) {
        if (sampledOut()) {
            return;
        }
        dev.pointsman.gateway.routing.bandit.SamplingKey parsed =
                dev.pointsman.gateway.routing.bandit.SamplingKey.parse(samplingKey);
        offer(new Op.Insert(entry(decisionId,
                parsed.tenant(),
                parsed.taskType(),
                "lints", provenance, chosen.id(), candidates,
                decisionRecord(samplingKey, candidates, selectionWeights, null, SAMPLER_LINTS,
                        paramsVersion, context),
                loggedPropensity(provenance, candidates, selectionWeights),
                json(snapshot), paramsVersion)));
    }

    /** Fills the reward columns + the R3 per-component breakdown (join by decisionId).
     *  {@code servedArm} is the arm that EARNED this reward - the row's action column stays the
     *  sampler's pick, so a ladder re-route (rule elimination, failed attempt) is visible as
     *  served_arm != action instead of silently miscounting the picked arm's traffic share. */
    public void recordReward(String decisionId, double reward, Long latencyMs, Double costUsd,
                             Map<String, Double> components, String servedArm) {
        // ts2: null is NOT MEASURED (a failure's latency, an unknown price's cost) - never a zero that reads as free
        offer(new Op.RewardUpdate(decisionId, reward, latencyMs, costUsd, json(components), servedArm));
    }

    /**
     * F4 (closure batch, 18 Oct 2026): projects one feedback operation of the caller onto the decision's row - a rating
     * ({@code score} 0 or 1) or a withdrawal ({@code withdrawn}, score null) of revision {@code revision}. The database
     * decides whether it applies (DecisionLogRepository#projectRating): only above the stored revision, so arrival
     * order, retries and a second writer cannot regress the row, and a withdrawal stays a tombstone. This records what
     * the CALLER submitted and the gateway accepted, independently of the learner's availability; it never says the
     * learner applied it (the learner keeps its own receipt, which may be {@code retraction_without_base}).
     */
    public void projectFeedback(String decisionId, Double score, long revision, boolean withdrawn) {
        if (revision < 0 || (!withdrawn && score == null)) {
            throw new IllegalArgumentException("a feedback projection needs a non-negative revision and, for a rating, a score");
        }
        offer(new Op.FeedbackProjection(decisionId, withdrawn ? null : score, revision, withdrawn,
                operationIdentity(decisionId, revision, withdrawn, withdrawn ? null : score)));
    }

    /** The canonical identity of one feedback operation: two arrivals with one revision and one identity are a retry,
     *  one revision with two identities is a conflict. */
    static String operationIdentity(String decisionId, long revision, boolean withdrawn, Double score) {
        String canonical = "feedback/v1\n" + decisionId + "\n" + revision + "\n"
                + (withdrawn ? "withdraw" : "rate " + score);
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private boolean sampledOut() {
        if (sampleRate >= 1.0 || ThreadLocalRandom.current().nextDouble() < sampleRate) {
            return false;
        }
        sampledOut.increment();
        return true;
    }

    private DecisionLogEntry entry(String decisionId, String tenant, String taskType,
                                   String strategy, String provenance, String action,
                                   List<RouteCandidate> candidates, String context,
                                   Double propensity, String posteriors, Long paramsVersion) {
        return new DecisionLogEntry(decisionId, Instant.now(), tenant, taskType, strategy,
                provenance, action,
                json(candidates.stream().map(RouteCandidate::id).toList()),
                context, propensity, posteriors, paramsVersion);
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            return "null";
        }
    }

    private void offer(Op op) {
        if (!running || !queue.offer(op)) {
            dropped(running ? "overflow" : "shutdown").increment();
            return;
        }
        enqueued.incrementAndGet();
    }

    /** Why the database did not apply a projection - counted, never acted on (the UPDATE already decided). */
    private String notApplied(Op.FeedbackProjection f) {
        List<Object[]> rows = repository.feedbackProjection(f.decisionId());
        if (rows.isEmpty()) {
            return "no_row";   // sampled out, pruned, or not written yet
        }
        Long stored = (Long) rows.getFirst()[0];
        if (stored != null && stored == f.revision()) {
            return f.operation().equals(rows.getFirst()[1]) ? "duplicate" : "conflict";
        }
        return "stale";        // a newer revision is stored (or arrived while this one was being applied)
    }

    private Counter feedbackOutcome(String outcome) {
        return Counter.builder("gateway.decision_log.feedback")
                .tag("outcome", outcome)
                .description("Caller feedback projected onto decision_log, by outcome: applied, duplicate (same "
                        + "revision, same operation), conflict (same revision, another operation), stale (a newer "
                        + "revision is stored) or no_row - only a revision above the stored one is ever applied")
                .register(meters);
    }

    private Counter dropped(String reason) {
        return Counter.builder("gateway.decision_log.dropped")
                .tag("reason", reason)
                .description("Decision-log operations dropped instead of written — counted, never silent")
                .register(meters);
    }

    // ── The single writer ─────────────────────────────────────────────────────

    private void consumeLoop() {
        while (running || !queue.isEmpty()) {
            try {
                Op op = queue.poll(200, TimeUnit.MILLISECONDS);
                if (op == null) {
                    continue;
                }
                try {
                    switch (op) {
                        case Op.Insert i -> {
                            repository.save(i.entry());
                            written.increment();
                        }
                        case Op.RewardUpdate r -> repository.updateReward(
                                r.decisionId(), r.reward(), r.latencyMs(), r.costUsd(),
                                r.componentsJson(), Instant.now(), r.servedArm());
                        case Op.FeedbackProjection f -> {
                            int applied = f.withdrawn()
                                    ? repository.projectWithdrawal(f.decisionId(), f.revision(), f.operation(),
                                            Instant.now())
                                    : repository.projectRating(f.decisionId(), f.score(), f.revision(),
                                            f.operation(), Instant.now());
                            feedbackOutcome(applied == 1 ? "applied" : notApplied(f)).increment();
                        }
                    }
                } catch (Exception e) {
                    dropped("write_failed").increment();
                    log.debug("decision-log write failed (analytics, non-fatal): {}", e.getMessage());
                } finally {
                    settled.incrementAndGet();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        Op remainder;
        while ((remainder = queue.poll()) != null) {
            dropped("shutdown").increment();
            settled.incrementAndGet();
        }
    }

    // Retention: the daily prune that lived here retired in retention-a — RetentionService is the one
    // deleter for decision_log (per-tenant, capped by pointsman.decision-log.retention-days), same commit,
    // so the table never had zero purge owners and never two.

    // ── Lifecycle + test seam (the 1d pattern) ────────────────────────────────

    @Override
    public void stop() {
        running = false;
        long deadline = System.currentTimeMillis() + drainTimeoutMs;
        while (!queue.isEmpty() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        consumer.interrupt();
        try {
            consumer.join(1_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public void start() {
        // Consumer starts in the constructor.
    }

    /** Deterministic drain for tests: waits until every accepted op is written or dropped. */
    public void awaitIdle(Duration timeout) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (settled.get() < enqueued.get() && System.currentTimeMillis() < deadline) {
            Thread.onSpinWait();
        }
    }
}
