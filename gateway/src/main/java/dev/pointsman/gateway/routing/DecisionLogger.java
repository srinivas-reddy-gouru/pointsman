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
 *       candidate is logged instead (+ params version) — exact-reconstructable offline to any
 *       precision, zero hot-path cost (preferred by the authority over online Monte Carlo);</li>
 *   <li>Thompson uniform_prior-provenance → exactly 1/n (posteriors logged as the implied
 *       Beta(1,1));</li>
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
        record RewardUpdate(String decisionId, double reward, long latencyMs, double costUsd,
                            String componentsJson, String servedArm) implements Op { }
        record FeedbackUpdate(String decisionId, double score) implements Op { }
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
    public void logBandit(String decisionId, String samplingKey, List<RouteCandidate> candidates,
                          RouteCandidate chosen, String provenance, BanditParameters params) {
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
        offer(new Op.Insert(entry(decisionId, tenant, taskType, BanditStrategy.NAME, provenance,
                chosen.id(), candidates, "{\"sampling_key\":" + json(samplingKey) + "}",
                posterior ? null : 1.0 / candidates.size(),
                json(snapshot),
                snapshotAvailable ? params.version() : null)));
    }

    /**
     * Logs a LinTS decision (R5): propensity NULL for posterior provenance (reconstructable
     * offline from the θ̂/chol snapshot, the R2 Thompson pattern), 1/n for prior-only cold
     * start; the snapshot JSON self-describes its sampler type in the posteriors column.
     */
    public void logLints(String decisionId, String samplingKey, List<RouteCandidate> candidates,
                         RouteCandidate chosen, String provenance, Map<String, Object> snapshot,
                         Long paramsVersion) {
        if (sampledOut()) {
            return;
        }
        dev.pointsman.gateway.routing.bandit.SamplingKey parsed =
                dev.pointsman.gateway.routing.bandit.SamplingKey.parse(samplingKey);
        boolean posterior = BanditStrategy.PROVENANCE_POSTERIOR.equals(provenance);
        offer(new Op.Insert(entry(decisionId,
                parsed.tenant(),
                parsed.taskType(),
                "lints", provenance, chosen.id(), candidates,
                "{\"sampling_key\":" + json(samplingKey) + "}",
                posterior ? null : 1.0 / candidates.size(),
                json(snapshot), paramsVersion)));
    }

    /** Fills the reward columns + the R3 per-component breakdown (join by decisionId).
     *  {@code servedArm} is the arm that EARNED this reward - the row's action column stays the
     *  sampler's pick, so a ladder re-route (rule elimination, failed attempt) is visible as
     *  served_arm != action instead of silently miscounting the picked arm's traffic share. */
    public void recordReward(String decisionId, double reward, long latencyMs, double costUsd,
                             Map<String, Double> components, String servedArm) {
        offer(new Op.RewardUpdate(decisionId, reward, latencyMs, costUsd, json(components), servedArm));
    }

    /** Fills the feedback column for a correlated late-feedback quality reward. */
    public void recordFeedback(String decisionId, double score) {
        offer(new Op.FeedbackUpdate(decisionId, score));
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
                        case Op.FeedbackUpdate f -> repository.updateFeedback(
                                f.decisionId(), f.score(), Instant.now());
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
