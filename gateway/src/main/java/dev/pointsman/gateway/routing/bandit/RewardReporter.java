package dev.pointsman.gateway.routing.bandit;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.RoutingOutcome;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded reward dispatch (WP3 1d) — the same bounded-writer discipline as the cache's async
 * store, the usage-ledger writer, and the intake gate, applied to the reward path.
 *
 * <p>Rewards flow through a BOUNDED queue consumed by one virtual thread that delivers to the
 * policy service with BOUNDED retries (Resilience4j exponential backoff; the client's circuit
 * breaker underneath makes a definitively-down learner fail fast, so the queue drains by counted
 * drops instead of clogging). Everything is bounded, everything observable:
 *
 * <ul>
 *   <li><b>Overflow drops the NEWEST</b> (the offered reward), counted by provenance. Reasoning:
 *       Beta posterior updates COMMUTE — α/β are order-independent sums, so a reward's information
 *       does not decay on queue-lifetime timescales and "freshest first" buys nothing; keeping
 *       already-admitted work honors the same admission semantics as the intake gate (shed at the
 *       door, never evict admitted work); and a failed {@code offer} is non-blocking on the
 *       request path, where drop-oldest would race the consumer.</li>
 *   <li><b>Retries exhausted</b> drops with its own reason tag; a reward is never retried
 *       unboundedly and never blocks the queue behind it beyond its backoff budget.</li>
 *   <li><b>Graceful shutdown</b> drains best-effort within a deadline, then counts the remainder
 *       as {@code reason=shutdown} — shutdown cannot hang on a dead learner.</li>
 * </ul>
 *
 * <h2>Feedback correlation (resolves the 1b TODO)</h2>
 * Bandit decision ids are gateway-minted since 1b, so the learner cannot correlate a bare
 * {@code decision_id}. This class keeps a bounded, TTL'd memory of recent decisions
 * (decisionId → sampling key + served arm + provenance); {@link #reportFeedback} looks the id up
 * and enqueues a SELF-DESCRIBING quality reward — late feedback correlates for the memory window
 * (default 15 min, vs the learner's old 30s pending-TTL). Unknown/expired ids are counted
 * ({@code gateway.bandit.feedback.uncorrelated}) and dropped — observable, never silent.
 *
 * <p>This bean only exists when {@code pointsman.bandit.enabled=true}; callers hold it as
 * {@code Optional<RewardReporter>}.
 */
@Service
@ConditionalOnProperty(name = "pointsman.bandit.enabled", havingValue = "true")
public class RewardReporter implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(RewardReporter.class);

    /** One queued reward: a request outcome (usage-based) or a feedback score (quality-based).
     *  {@code traceContext} is the ORIGINATING request's trace, captured at enqueue time on the
     *  request thread — the dispatch thread parents the reward span to it (null = untraced). */
    private record PendingReward(String decisionId, String tenant, String taskType,
                                 String composition, String arm,
                                 String provenance, long latencyMs, String model, Usage usage,
                                 String finishReason, Double feedbackScore,
                                 java.util.List<String> candidateArms, boolean failed,
                                 // R6: a rating's revision, so a re-submitted rating REPLACES its
                                 // predecessor at the learner instead of counting twice; the
                                 // request-time observation and a failure are revision 0.
                                 long revision,
                                 io.micrometer.tracing.TraceContext traceContext,
                                 // F03: the context the decision was MADE with; null for a
                                 // pre-F03 outcome or a rating correlated only by envelope
                                 dev.pointsman.gateway.routing.strategy.DecisionContext decisionContext,
                                 // A3: the prices the request was ADMITTED with, frozen at enqueue as a minimal
                                 // record (the served model and the candidates only); null on a failure or a rating
                                 RegistrySnapshot prices,
                                 // ts2: when the gateway made the decision (the learner's history window)
                                 long decisionAtMs,
                                 // ts2: a rating revision that withdraws the rating
                                 boolean retract,
                                 // the key's learning semantics: ts2 for every key this gateway composes; ts1 only
                                 // for a rating carried by an envelope minted before the semantics changed
                                 boolean ts2) {
        boolean isFeedback() {
            return feedbackScore != null || retract;
        }
    }

    /** What {@link #reportFeedback} needs to self-describe a late quality reward. The trace context
     *  makes even a minutes-late feedback reward land in the ORIGINATING request's trace. */
    private record CorrelationMemo(String samplingKey, String armId, String provenance,
                                   java.util.UUID ownerKeyId,   // NEW-1: the key that MADE this decision
                                   io.micrometer.tracing.TraceContext traceContext,
                                   dev.pointsman.gateway.routing.strategy.DecisionContext decisionContext,
                                   long decisionAtMs) { }

    private final PolicyClient     policyClient;
    private final RewardComputer   rewardComputer;
    private final ModelRegistry    registry;
    private final dev.pointsman.gateway.routing.DecisionLogger decisionLogger;
    private final RewardProperties rewardProps;
    private final java.util.Optional<JudgeScorer> judgeScorer;
    private final dev.pointsman.gateway.observability.GatewayTracing tracing;

    private final ArrayBlockingQueue<PendingReward> queue;
    private final Cache<String, CorrelationMemo> recentDecisions;
    /** M-2: verifies a rating that arrived at an instance which did not make the decision.
     *  Setter-injected (the M-1 door precedent) so the six hand-built fixtures stay untouched;
     *  absent means memo-only correlation, which is exactly the pre-M-2 behaviour. */
    private volatile DecisionEnvelopeSeal envelopeSeal;
    private final Retry retry;
    private final long drainTimeoutMs;

    private final Thread consumer;
    private volatile boolean running = true;
    private final AtomicBoolean delivering = new AtomicBoolean(false);
    private final AtomicLong enqueued = new AtomicLong();
    private final AtomicLong settled  = new AtomicLong();

    private final Counter delivered;
    private final Counter uncorrelatedFeedback;
    private final Counter unauthorizedFeedback;   // NEW-1: feedback for a decision the submitter didn't make
    /** Requests the active composition could not score for want of ANY quality signal. */
    private final Counter noQualitySignal;
    private final java.util.concurrent.ConcurrentHashMap<String, QualitySignalWatch> qualityWatch =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The idle-knob watch (2026-09-01, the length-is-not-quality slice's companion): a HIGH
     * quality preference with no feedback arriving means the knob is doing nothing yet - the
     * routing is correct (unrated traffic composes as pure efficiency at every preference,
     * by the partition ruling), but it is not what an operator who set 0.9 thinks they
     * bought, and a condition that does not heal itself gets an operator-action log (the
     * billing-exhaustion precedent: a rate limit resolves on its own; an operator sending no
     * feedback keeps doing that until somebody tells them).
     *
     * <p>THE WINDOW IS COUNT-BASED, the last {@value #QUALITY_WINDOW} reward events per task,
     * because a time window fires on quiet periods (three unrated requests in a quiet hour
     * read as zero percent) while a count window is load-proportional: under real traffic an
     * operator learns within minutes, and a task with no traffic never alarms about a knob
     * that is not being consulted. Both constants are COMPILED-IN deliberately (the
     * .env.example precedent): the fix for the underlying condition is sending feedback, not
     * tuning the alarm.
     *
     * <p>State-change-loud: the WARN fires once per entry into the idle state (window full,
     * zero rated, preference above {@value #QUALITY_WARN_PREFERENCE}) and re-arms when a
     * rating arrives; the gauge and the transition counter carry the condition continuously
     * for dashboards.
     */
    private final class QualitySignalWatch {
        private final boolean[] rated = new boolean[QUALITY_WINDOW];
        private int next = 0;
        private int seen = 0;
        private int ratedCount = 0;
        private boolean warned = false;

        synchronized void record(String taskType, boolean wasRated) {
            if (seen >= QUALITY_WINDOW && rated[next]) {
                ratedCount--;
            }
            rated[next] = wasRated;
            if (wasRated) {
                ratedCount++;
            }
            next = (next + 1) % QUALITY_WINDOW;
            if (seen < QUALITY_WINDOW) {
                seen++;
            }
            if (wasRated) {
                warned = false;                       // re-arm: the condition healed
                return;
            }
            double preference = rewardProps.qualityPreferenceFor(taskType);
            if (!warned && seen >= QUALITY_WINDOW && ratedCount == 0
                    && preference > QUALITY_WARN_PREFERENCE) {
                warned = true;
                idleKnob.increment();
                log.warn("[bandit] quality preference is {} for task '{}' but 0 of the last {} "
                        + "requests carried feedback - the preference has no effect until "
                        + "ratings arrive at POST /v1/feedback (or the judge is enabled)",
                        preference, taskType, QUALITY_WINDOW);
            }
        }

        synchronized double fraction() {
            return seen == 0 ? Double.NaN : (double) ratedCount / seen;
        }
    }

    private static final int QUALITY_WINDOW = 200;
    private static final double QUALITY_WARN_PREFERENCE = 0.5;
    private final Counter idleKnob;

    private void watchQualitySignal(String taskType, boolean wasRated) {
        String task = taskType == null ? "unknown" : taskType;
        qualityWatch.computeIfAbsent(task, t -> {
            QualitySignalWatch w = new QualitySignalWatch();
            io.micrometer.core.instrument.Gauge
                    .builder("pointsman.bandit.quality_signal.rated_fraction", w,
                            QualitySignalWatch::fraction)
                    .tag("task", t)
                    .register(meters);
            return w;
        }).record(task, wasRated);
    }
    private final MeterRegistry meters;
    /** How long after its memo (or envelope) is written a rating may still arrive: the decision memory's TTL. */
    private final long memoryTtlMs;
    /** Whether the last completed decision's rating horizon exceeded the learner's history window (state-change log). */
    private volatile boolean ratingHorizonBeyondWindow;

    public RewardReporter(PolicyClient policyClient, RewardComputer rewardComputer,
                          ModelRegistry registry,
                          dev.pointsman.gateway.routing.DecisionLogger decisionLogger,
                          RewardProperties rewardProps,
                          java.util.Optional<JudgeScorer> judgeScorer,
                          dev.pointsman.gateway.observability.GatewayTracing tracing,
                          MeterRegistry meters,
                          @Value("${pointsman.bandit.reward-queue-size:1000}") int queueSize,
                          @Value("${pointsman.bandit.reward-retry-attempts:3}") int retryAttempts,
                          @Value("${pointsman.bandit.reward-retry-backoff-ms:250}") long retryBackoffMs,
                          @Value("${pointsman.bandit.reward-drain-timeout-ms:5000}") long drainTimeoutMs,
                          @Value("${pointsman.bandit.decision-memory-ttl-min:15}") long memoryTtlMin,
                          @Value("${pointsman.bandit.decision-memory-max:50000}") long memoryMax) {
        this.policyClient   = policyClient;
        this.rewardComputer = rewardComputer;
        this.registry       = registry;
        this.decisionLogger = decisionLogger;
        this.rewardProps    = rewardProps;
        this.judgeScorer    = judgeScorer;
        this.tracing        = tracing;
        this.meters         = meters;
        this.queue          = new ArrayBlockingQueue<>(queueSize);
        this.drainTimeoutMs = drainTimeoutMs;
        this.recentDecisions = Caffeine.newBuilder()
                .maximumSize(memoryMax)
                .expireAfterWrite(Duration.ofMinutes(memoryTtlMin))
                .build();
        this.memoryTtlMs = memoryTtlMin * 60_000L;
        this.retry = Retry.of("policy-reward", RetryConfig.custom()
                .ignoreExceptions(PolicyClient.RewardRefused.class)   // a definitive answer: retrying cannot succeed
                .maxAttempts(retryAttempts)
                .intervalFunction(IntervalFunction.ofExponentialBackoff(retryBackoffMs, 2.0))
                .build());

        this.delivered = Counter.builder("gateway.bandit.rewards.delivered")
                .description("Rewards successfully delivered to the policy service")
                .register(meters);
        this.uncorrelatedFeedback = Counter.builder("gateway.bandit.feedback.uncorrelated")
                .description("Feedback whose decision id was unknown/expired — dropped, counted")
                .register(meters);
        this.unauthorizedFeedback = Counter.builder("gateway.bandit.feedback.unauthorized")
                .description("NEW-1: feedback for a decision the submitting key did not make — dropped, counted")
                .register(meters);
        this.idleKnob = Counter.builder("pointsman.bandit.quality_signal.idle_knob")
                .description("transitions into: high quality preference, zero rated traffic in the window")
                .register(meters);
        this.noQualitySignal = Counter.builder("gateway.bandit.rewards.no_quality_signal")
                .description("Requests the active reward composition could not score because no "
                        + "quality component was observed at all - reported as an ABSENT reward, "
                        + "never as zero and never as neutral (see RewardComposition)")
                .register(meters);
        Gauge.builder("gateway.bandit.rewards.queue.depth", queue::size)
                .description("Rewards waiting for dispatch (bounded)")
                .register(meters);

        this.consumer = Thread.ofVirtual().name("reward-dispatch").start(this::consumeLoop);
    }

    // ── Producers (request path: enqueue-only, never blocks, never throws) ───

    /**
     * Enqueues the reward for a bandit-served request and remembers the decision for late
     * feedback correlation. Bounded: on a full queue the reward is dropped and counted.
     */
    public void reportAsync(RoutingOutcome outcome, long latencyMs,
                            String model, Usage usage, String finishReason, java.util.UUID ownerKeyId) {
        reportAsync(outcome, latencyMs, model, usage, finishReason, ownerKeyId, null);
    }

    /**
     * As above, priced with the snapshot the request was ADMITTED with ({@code admitted}; null reads the live registry
     * HERE, on the request path, which is the same moment for a caller that recorded none). Audit A3: the reward worker
     * consumes only what the request path froze, so a model repriced while its reward waits in the queue cannot reach
     * the reward of a request admitted before.
     */
    public void reportAsync(RoutingOutcome outcome, long latencyMs, String model, Usage usage, String finishReason,
                            java.util.UUID ownerKeyId, RegistrySnapshot admitted) {
        // M-KEY-REDERIVED holds: the KEY is copied verbatim from the decision and never rebuilt.
        // What happens here is the reverse - the key is SPLIT into the parts the wire carries, so
        // the learner reassembles the identical key from (tenant, task_type, reward_composition).
        SamplingKey key = SamplingKey.parse(outcome.samplingKey());

        io.micrometer.tracing.TraceContext trace = tracing.captureContext();
        recentDecisions.put(outcome.decisionId(),
                new CorrelationMemo(outcome.samplingKey(), outcome.armId(), outcome.provenance(),
                        ownerKeyId, trace, outcome.decisionContext(), outcome.callStartMs()));
        checkRatingHorizon(outcome.callStartMs());

        offer(new PendingReward(outcome.decisionId(), key.tenant(), key.taskType(),
                key.composition(), outcome.armId(),
                outcome.provenance(), latencyMs, model, usage, finishReason, null,
                outcome.candidateArms(), false, 0L, trace, outcome.decisionContext(),
                frozenPrices(admitted, model, outcome.candidateArms()), outcome.callStartMs(), false, key.ts2()));
    }

    /**
     * The minimal immutable price record (audit A3): the served model's and the candidates' registry entries, each
     * resolved now and keyed by the exact name the worker will look up, in a snapshot holding nothing else - never the
     * whole registry, so a queued reward retains a few entries rather than the catalogue. Entries are immutable records.
     */
    private RegistrySnapshot frozenPrices(RegistrySnapshot admitted, String model, java.util.List<String> candidates) {
        RegistrySnapshot from = admitted != null ? admitted : registry.snapshot();
        if (from == null) {
            return null;
        }
        java.util.Map<String, RegistrySnapshot.ModelEntry> entries = new java.util.HashMap<>();
        freeze(entries, from, model);
        if (candidates != null) {
            for (String arm : candidates) {
                freeze(entries, from, modelOf(arm));
            }
        }
        return new RegistrySnapshot(from.version(), entries, java.util.Map.of(), java.util.Map.of(), java.util.Map.of());
    }

    private static void freeze(java.util.Map<String, RegistrySnapshot.ModelEntry> entries, RegistrySnapshot from,
                               String model) {
        RegistrySnapshot.ModelEntry e = model == null ? null : from.entry(model);
        if (e != null) {
            entries.put(model, e);
        }
    }

    private static String modelOf(String arm) {
        return arm == null ? null : arm.contains(":") ? arm.substring(arm.indexOf(':') + 1) : arm;
    }

    /**
     * R3 error_penalty: a FAILED request (provider 5xx/timeout/exhausted chain) rewards the
     * floor — pre-R3, errored requests produced no reward and the bandit never learned an arm
     * was failing. Called by the controller on the failure paths; the floor override in
     * {@link RewardComputer} makes a fast error unable to score well on latency.
     */
    public void reportFailure(RoutingOutcome outcome) {
        if (outcome == null || outcome.decisionId() == null) {
            return;   // no bandit decision → nothing to learn from
        }
        SamplingKey key = SamplingKey.parse(outcome.samplingKey());
        offer(new PendingReward(outcome.decisionId(), key.tenant(), key.taskType(),
                key.composition(),
                outcome.armId(), outcome.provenance(), 0L, null, null, null, null,
                null, true, 0L, tracing.captureContext(), outcome.decisionContext(),
                null, outcome.callStartMs(), false, key.ts2()));
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setEnvelopeSeal(DecisionEnvelopeSeal envelopeSeal) {
        this.envelopeSeal = envelopeSeal;
    }

    /** The envelope for a decision this instance just made, for the caller to send back with a
     *  rating (M-2). Empty when there is no owner, no pepper, or no bandit decision. */
    public java.util.Optional<String> sealDecision(RoutingOutcome outcome, java.util.UUID ownerKeyId) {
        DecisionEnvelopeSeal seal = envelopeSeal;
        if (seal == null || outcome == null || outcome.decisionId() == null) {
            return java.util.Optional.empty();
        }
        io.micrometer.tracing.TraceContext trace = tracing.captureContext();
        long now = System.currentTimeMillis();
        // the decision time is the call's start - the instant the memo records - so both correlation routes post the
        // same ts2 identity; the seal time only bounds the envelope's validity
        long decidedAt = outcome.callStartMs() > 0 && outcome.callStartMs() <= now ? outcome.callStartMs() : now;
        return seal.seal(new DecisionEnvelope(outcome.decisionId(), outcome.samplingKey(),
                outcome.armId(), outcome.provenance(),
                trace == null ? null : trace.traceId(), trace == null ? null : trace.spanId(),
                trace != null && Boolean.TRUE.equals(trace.sampled()),
                now, outcome.decisionContext(), decidedAt), ownerKeyId);
    }

    /**
     * A rating can arrive up to the request's own duration PLUS the decision memory's TTL after the decision time the
     * learner files it under (the memo and the envelope are both written once the provider has answered). When that
     * horizon exceeds the learner's published history window, authentic late ratings will be refused
     * {@code outside_history_window}: counted per decision, logged on the change of state.
     */
    private void checkRatingHorizon(long decidedAtMs) {
        if (decidedAtMs <= 0) {
            return;
        }
        long horizon = Math.max(0L, System.currentTimeMillis() - decidedAtMs) + memoryTtlMs;
        policyClient.lastHistory().ifPresent(h -> {
            boolean beyond = horizon > h.windowMs();
            if (beyond) {
                Counter.builder("gateway.bandit.feedback.horizon_beyond_window")
                        .description("Decisions whose rating horizon (request duration + decision-memory TTL) exceeds "
                                + "the learner's history window: a late rating for them will be refused")
                        .register(meters).increment();
            }
            if (beyond && !ratingHorizonBeyondWindow) {
                log.warn("A decision's rating horizon ({} ms: its request duration plus the decision-memory TTL) exceeds "
                        + "the learner's history window ({} ms): a late rating for it will be refused "
                        + "outside_history_window. Raise BANDIT_HISTORY_WINDOW_S on the learner, or lower "
                        + "pointsman.bandit.decision-memory-ttl-min.", horizon, h.windowMs());
            }
            ratingHorizonBeyondWindow = beyond;
        });
    }

    /**
     * Correlates late feedback and enqueues a self-describing quality reward. Returns false (and
     * counts) when the rating cannot be attributed.
     *
     * <p><b>Two routes, and which wins (M-2).</b> The local memo is consulted FIRST and wins
     * whenever it hits: it is this instance's own record of what it decided, written at decision
     * time, and it holds the live {@code TraceContext} object rather than ids that must be rebuilt.
     * The envelope is the fallback for the N-1 instances that did not decide - which, behind a
     * round-robin balancer, is where a rating lands with probability (N-1)/N. The two cannot
     * disagree: both are copies of the same facts taken at the same moment. The decision id read
     * off an unverified envelope is used ONLY to look in the memo, whose own ownership check is
     * authoritative, so a forged payload naming a real decision gains nothing.
     */
    public boolean reportFeedback(String submitted, double score, java.util.UUID submitterKeyId) {
        return reportFeedback(submitted, score, submitterKeyId, 0L);
    }

    public boolean reportFeedback(String submitted, double score, java.util.UUID submitterKeyId, long revision) {
        return reportFeedback(submitted, score, submitterKeyId, revision, false);
    }

    /**
     * With {@code retract}: a rating revision that WITHDRAWS the decision's rating (contract section 4), returning the
     * decision to its base composition - a separate operation from a rating of zero, which is a rating. The score is
     * ignored on a retraction. A ts1 (pre-semantics) decision has no retraction; it is refused and counted uncorrelated.
     */
    public boolean reportFeedback(String submitted, double score, java.util.UUID submitterKeyId, long revision,
                                  boolean retract) {
        if (revision < 0) throw new IllegalArgumentException("feedback revision must be non-negative");
        String decisionId = DecisionEnvelope.looksLikeEnvelope(submitted)
                ? DecisionEnvelope.unverifiedDecisionId(submitted).orElse(submitted)
                : submitted;
        CorrelationMemo memo = recentDecisions.getIfPresent(decisionId);
        if (memo == null) {
            return correlateByEnvelope(submitted, decisionId, score, submitterKeyId, revision, retract);
        }
        // NEW-1: only the KEY that made the decision may reward it. An anonymous decision (null owner) and
        // an anonymous submitter (null key) NEVER influence learning — an anon caller has no stable identity
        // across the decision→feedback request gap, so it can neither own nor claim a decision. This closes
        // targeted reward poisoning (a caller down-voting another caller's decisions).
        if (memo.ownerKeyId() == null || submitterKeyId == null
                || !submitterKeyId.equals(memo.ownerKeyId())) {
            unauthorizedFeedback.increment();
            log.debug("[feedback] rejected decisionId={}: not owned by the submitting key", decisionId);
            return false;
        }
        SamplingKey key = SamplingKey.parse(memo.samplingKey());
        if (retract && !key.ts2()) {
            uncorrelatedFeedback.increment();
            return false;
        }
        offer(new PendingReward(decisionId, key.tenant(), key.taskType(), key.composition(),
                memo.armId(), memo.provenance(), 0L, null, null, null, retract ? null : score, null, false,
                revision,
                memo.traceContext(),     // the ORIGINATING request's trace, not the feedback call's
                memo.decisionContext(),     // F03: the context it was decided with
                null, memo.decisionAtMs(), retract, key.ts2()));
        return true;
    }

    /** The memo missed: another instance decided this. Verify what the rating carried (M-2). */
    private boolean correlateByEnvelope(String submitted, String decisionId, double score,
                                        java.util.UUID submitterKeyId, long revision, boolean retract) {
        DecisionEnvelopeSeal seal = envelopeSeal;
        DecisionEnvelopeSeal.Opened opened = seal == null
                ? new DecisionEnvelopeSeal.Opened(DecisionEnvelopeSeal.Verdict.NOT_AN_ENVELOPE, null)
                : seal.open(submitted, submitterKeyId);
        switch (opened.verdict()) {
            case OK -> {
                DecisionEnvelope envelope = opened.envelope();
                SamplingKey key = SamplingKey.parse(envelope.samplingKey());
                if (retract && !key.ts2()) {
                    uncorrelatedFeedback.increment();
                    return false;
                }
                // ts2: the decision time is the SIGNED envelope's own, never a caller-supplied timestamp
                offer(new PendingReward(envelope.decisionId(), key.tenant(), key.taskType(),
                        key.composition(), envelope.armId(), envelope.provenance(), 0L, null, null,
                        null, retract ? null : score, null, false, revision,
                        tracing.contextFrom(envelope.traceId(), envelope.spanId(), envelope.sampled()),
                        envelope.decisionContext(), null, envelope.decisionAtMs(), retract, key.ts2()));
                return true;
            }
            case BAD_SIGNATURE -> {
                // Cannot prove the submitter made this decision: the NEW-1 refusal, by signature.
                unauthorizedFeedback.increment();
                log.debug("[feedback] rejected decisionId={}: envelope does not verify for the submitting key",
                        decisionId);
                return false;
            }
            default -> {
                // Unknown id, an expired envelope, or a malformed one: nothing to attribute.
                uncorrelatedFeedback.increment();
                log.debug("[feedback] uncorrelated decisionId={} ({})", decisionId, opened.verdict());
                return false;
            }
        }
    }

    // Revision order belongs to the client, not gateway wall clocks. A retry reuses the same
    // decision/revision pair; changing a rating increments it. Omission means the first rating (0).

    private void offer(PendingReward reward) {
        if (!running || !queue.offer(reward)) {
            dropped(running ? "overflow" : "shutdown", reward.provenance()).increment();
            return;
        }
        enqueued.incrementAndGet();
    }

    private Counter dropped(String reason, String provenance) {
        return Counter.builder("gateway.bandit.rewards.dropped")
                .tag("reason", reason)
                .tag("provenance", provenance == null ? "none" : provenance)
                .description("Rewards dropped instead of delivered — bounded everything, observable always")
                .register(meters);
    }

    // ── Consumer: one virtual thread, bounded retries per item ───────────────

    private void consumeLoop() {
        while (running || !queue.isEmpty()) {
            try {
                PendingReward pending = queue.poll(200, TimeUnit.MILLISECONDS);
                if (pending == null) {
                    continue;
                }
                delivering.set(true);
                try {
                    deliverWithRetry(pending);
                } finally {
                    delivering.set(false);
                    settled.incrementAndGet();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        // Whatever remains after the drain deadline is dropped, visibly.
        PendingReward remainder;
        while ((remainder = queue.poll()) != null) {
            dropped("shutdown", remainder.provenance()).increment();
            settled.incrementAndGet();
        }
    }

    private void deliverWithRetry(PendingReward p) {
        try {
            PolicyRewardRequest request = buildRequest(p);
            if (request == null) {
                return;   // the composition had nothing to say about this request; already counted
            }
            // R4 monitoring: the per-arm reward stream as a live metric — a dashboard computes
            // windowed rate-change over it (the "this arm is drifting" proxy). Arm cardinality is
            // bounded by the candidate catalog. Recorded at computed-reward time, delivery-independent.
            Double observed = observedReward(request);
            if (p.arm() != null && observed != null) {
                io.micrometer.core.instrument.DistributionSummary
                        .builder("gateway.bandit.reward.observed")
                        .tag("arm", p.arm())
                        .description("Composed rewards per arm — windowed rate change is the drift proxy")
                        .register(meters)
                        .record(observed);
            }
            // The reward SPAN: created on this dispatch thread, parented to the ORIGINATING
            // request's trace (context captured at enqueue) — the closed learning loop made
            // visible in the waterfall, trailing the request by the queue+delivery time. It
            // rethrows on failure so the bounded-drop accounting below still fires.
            tracing.emitInContext(p.traceContext(), "bandit.reward", span -> {
                dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.decision_id", p.decisionId());
                dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.arm", p.arm());
                dev.pointsman.gateway.observability.GatewayTracing.tag(span, "pointsman.provenance", p.provenance());
                // O-4 (the O-2 handoff, renamed ONCE): the composed reward as a SemConv GenAI evaluation
                // score (gen_ai.evaluation.*, Development status). Slice ③ keeps the reward pure of
                // lifecycle policy, so this score honestly means OUTCOME QUALITY ∈ [0,1]. Tied to the
                // pointsman.decision_id above. pointsman.reward is GONE — a rename, not an addition.
                if (observed != null) {
                    dev.pointsman.gateway.observability.GatewayTracing.tag(span, "gen_ai.evaluation.name",
                            "bandit_reward");
                    dev.pointsman.gateway.observability.GatewayTracing.tag(span, "gen_ai.evaluation.score.value",
                            String.format(java.util.Locale.ROOT, "%.4f", observed));
                }
                retry.executeRunnable(() -> policyClient.rewardOrThrow(request));
            });
            delivered.increment();
        } catch (PolicyClient.RewardRefused refused) {
            // the learner answered and will not apply this event (window, capacity, conflict, mismatch): counted under
            // its own closed-vocabulary reason, never mixed up with an unreachable learner
            dropped("refused_" + refused.reason(), p.provenance()).increment();
            log.debug("[bandit] reward refused by the learner: decisionId={} ({})", p.decisionId(), refused.reason());
        } catch (Exception e) {
            dropped("retries_exhausted", p.provenance()).increment();
            log.debug("[bandit] reward dropped after bounded retries: decisionId={} ({})",
                    p.decisionId(), e.getMessage());
        }
    }

    private PolicyRewardRequest buildRequest(PendingReward p) {
        String semantics = p.ts2() ? PolicyRewardRequest.SEMANTICS_TS2 : null;
        if (p.isFeedback()) {
            // R2: the observed feedback joins the decision log regardless of learner delivery —
            // OPE cares about the reward that HAPPENED, not whether the learner received it.
            // F4 (closure batch, 18 Oct 2026): with its revision, so the database applies it only above the stored one
            // - a delayed retry or an older withdrawal can no longer regress the row, and a withdrawal is a tombstone.
            if (decisionLogger != null && (p.retract() || p.feedbackScore() != null)) {
                decisionLogger.projectFeedback(p.decisionId(), p.retract() ? null : p.feedbackScore(), p.revision(),
                        p.retract());
            }
            watchQualitySignal(p.taskType(), true);
            if (p.ts2()) {
                // ts2 (contract section 4): a rating is not an observation. It REVISES the target of its decision's
                // completion, which the learner recomposes from that completion's immutable context with this score as
                // the explicit component - so it carries no weight (one decision is one unit at any preference), and
                // no latency or cost: the decision already has both, and inventing an instant, free cycle here is what
                // erased RATE's denominator (audit A2c). The decision time is the memo's or the signed envelope's.
                return new PolicyRewardRequest(p.decisionId(), p.feedbackScore() == null ? 0.0 : p.feedbackScore(),
                        null, null, p.feedbackScore(), p.tenant(), p.taskType(), p.arm(), p.provenance(), 1.0, null,
                        p.composition(), PolicyRewardRequest.SIGNAL_FEEDBACK, p.revision(),
                        PolicyRewardRequest.DecisionContextDto.of(p.decisionContext()), semantics, null,
                        p.decisionAtMs(), p.retract() ? Boolean.TRUE : null);
            }
            // ts1 (a rating whose envelope predates the semantics tag): the legacy weighted event, kept so the frozen
            // ts1 posterior it belongs to keeps its recorded meaning. THE WEIGHT TRAVELS WITH THE EVENT there: feedback
            // arrived too late to join the composition, so it went as its own event carrying p/(1-p) observations.
            return new PolicyRewardRequest(p.decisionId(), p.feedbackScore(), 0L, 0.0,
                    p.feedbackScore(), p.tenant(), p.taskType(), p.arm(), p.provenance(),
                    rewardComputer.lateExplicitWeight(p.taskType()), null,
                    p.composition(), PolicyRewardRequest.SIGNAL_FEEDBACK, p.revision(),
                    // The signed decision-time context corrects the original LinTS observation.
                    PolicyRewardRequest.DecisionContextDto.of(p.decisionContext()));
        }
        if (p.failed()) {
            RewardComputer.RewardBreakdown floor = rewardComputer.compute(
                    RewardComputer.RewardSignals.failure(), p.tenant(), p.taskType());
            if (p.ts2()) {
                // one observation of THIS arm, target 0; no latency or cost was measured, so none is invented
                if (decisionLogger != null) {
                    decisionLogger.recordReward(p.decisionId(), floor.reward(), null, null, floor.components(),
                            p.arm());
                }
                return new PolicyRewardRequest(p.decisionId(), floor.reward(), null, null, null, p.tenant(),
                        p.taskType(), p.arm(), p.provenance(), 1.0, null, p.composition(),
                        PolicyRewardRequest.SIGNAL_FAILURE, 0L,
                        PolicyRewardRequest.DecisionContextDto.of(p.decisionContext()), semantics, null,
                        p.decisionAtMs(), null);
            }
            if (decisionLogger != null) {
                decisionLogger.recordReward(p.decisionId(), floor.reward(), 0L, 0.0,
                        floor.components(), p.arm());
            }
            return new PolicyRewardRequest(p.decisionId(), floor.reward(), 0L, 0.0,
                    null, p.tenant(), p.taskType(), p.arm(), p.provenance(), 1.0, null,
                    p.composition(), PolicyRewardRequest.SIGNAL_FAILURE, 0L,
                    PolicyRewardRequest.DecisionContextDto.of(p.decisionContext()));   // F03, same rule
        }
        // ── a completion, priced ONLY from what the request path froze (audit A3) ──
        Usage usage = p.usage();
        String usageProblem = usageProblem(usage);
        RegistrySnapshot prices = p.prices();
        String model = p.model();
        boolean priced = prices != null && model != null && prices.isPriced(model);
        String priceClass = !priced ? PRICE_UNKNOWN : isFree(prices.entry(model)) ? PRICE_FREE : PRICE_DECLARED;
        // Unknown is not free: no price, no usage, or usage that does not add up means no cost - neither a zero bill
        // nor a cost component. The SAME pricing function the ledger settles with, at the same admitted prices.
        String costAbsent = !priced ? "unknown_price" : usageProblem;
        BigDecimal cost = costAbsent == null ? dev.pointsman.gateway.tenancy.UsageCosts.cost(prices, model, usage, null)
                : null;
        if (!priced) {
            Counter.builder("pointsman.bandit.reward.unpriced_arm")
                    .description("Rewards for an arm with no declared price: the cost is unknown, so the reward has "
                            + "no cost component and no cost (an unknown price is not a free one)")
                    .tag("model", String.valueOf(model))
                    .register(meters)
                    .increment();
        }
        // R3 relative cost: the candidate set's hypothetical costs at THIS request's token counts, under the same
        // admitted prices. An alternative with no declared price is not on the table at any price: excluded, never 0.
        java.util.List<Double> candidateCosts = null;
        if (cost != null && p.candidateArms() != null && p.candidateArms().size() >= 2) {
            java.util.List<Double> pricedAlternatives = new java.util.ArrayList<>();
            for (String arm : p.candidateArms()) {
                String m = modelOf(arm);
                if (m != null && prices.isPriced(m)) {
                    pricedAlternatives.add(prices.cost(m, usage.promptTokens(), usage.completionTokens()).doubleValue());
                }
            }
            candidateCosts = pricedAlternatives;
        }
        // R3 Layer-4 hook: the judge fires only when a scorer bean exists, the tenant/operator
        // enabled it, AND the unbiased sampling gate admits this request (it costs a model call —
        // never on every request). Runs HERE on the reward consumer thread, off every hot path.
        Double judgeScore = null;
        if (judgeScorer.isPresent() && rewardProps.judge().enabled()
                && java.util.concurrent.ThreadLocalRandom.current().nextDouble() < rewardProps.judge().sampleRate()) {
            judgeScore = judgeScorer.get().score(model, p.taskType()).orElse(null);
        }
        boolean usable = usageProblem == null;
        RewardComputer.RewardSignals signals = new RewardComputer.RewardSignals(false, p.latencyMs(),
                p.finishReason(), usable ? usage.promptTokens() : null, usable ? usage.completionTokens() : null,
                cost == null ? 0.0 : cost.doubleValue(), candidateCosts, null, judgeScore,
                usable && usage.wroteCache());
        RewardComputer.RewardBreakdown breakdown = rewardComputer.compute(signals, p.tenant(), p.taskType());
        watchQualitySignal(p.taskType(), judgeScore != null);
        Double costUsd = cost == null ? null : cost.doubleValue();
        if (!breakdown.present()) {
            // No quality component was observed at all, under a composition whose numerator IS
            // quality. There is no rate to report and both fillings are dishonest (see
            // RewardComposition). Nothing joins the decision log: a null reward column reads as
            // "not observed", which is the truth. Counted, never silent.
            noQualitySignal.increment();
            log.debug("[bandit] no reward for decisionId={}: composition needs a quality signal "
                    + "and none was observed (provider returned no usage?)", p.decisionId());
            if (!p.ts2()) {
                return null;
            }
            // ts2 still delivers the completion, with its context and no reward: the learner records it UNAPPLIED
            // (awaiting_quality) and applies it at its first rating, which then has the consumption to divide by.
        } else if (decisionLogger != null) {
            // p.arm() is the SERVED arm (the withArm re-based outcome) - the divergence column.
            decisionLogger.recordReward(p.decisionId(), breakdown.reward(), p.latencyMs(), costUsd,
                    breakdown.components(), p.arm());
        }
        // R5: ship raw ln(prompt tokens) so the learner can update LinTS state. Since F03 this
        // is the DECISION-TIME estimate the arm was sampled with, when the decision carried one;
        // the provider's prompt count is an outcome measure (tokenizers, formatting and
        // truncation make it differ) and must not silently replace the context. A pre-F03
        // outcome, which carries no context, still falls back to the provider count.
        Double logPromptLength;
        if (p.decisionContext() != null) {
            logPromptLength = p.decisionContext().logPromptLength();
        } else {
            // not a ternary: a primitive branch beside a null one unboxes the null (an NPE
            // that dropped every context-less reward with no usage, caught by the wire pins)
            logPromptLength = usable && usage.promptTokens() > 0 ? Math.log(usage.promptTokens()) : null;
        }
        if (!p.ts2()) {
            return new PolicyRewardRequest(p.decisionId(), breakdown.reward(), p.latencyMs(),
                    costUsd == null ? 0.0 : costUsd, null, p.tenant(), p.taskType(), p.arm(), p.provenance(),
                    1.0,   // the request-time reward IS the composition - it carries no extra weight
                    logPromptLength, p.composition(), PolicyRewardRequest.SIGNAL_COMPLETION, 0L,
                    PolicyRewardRequest.DecisionContextDto.of(p.decisionContext()));
        }
        java.util.Map<String, Double> base = new java.util.LinkedHashMap<>(breakdown.components());
        base.remove(RewardProperties.EXPLICIT);   // never present on the request path; a rating is never the base
        PolicyRewardRequest.RewardContextDto context = new PolicyRewardRequest.RewardContextDto(
                rewardComputer.composition() == RewardComposition.RATE ? "rate" : "additive",
                rewardComputer.qualityPreferenceFor(p.taskType()), rewardComputer.contextWeights(p.tenant()),
                rewardComputer.latencyTargetMs(), p.latencyMs(), base,
                costAbsent != null ? costAbsent : RewardComputer.costAbsentReason(signals, breakdown),
                costUsd, priceClass, providerOf(p.arm()), model);
        return new PolicyRewardRequest(p.decisionId(), breakdown.present() ? breakdown.reward() : 0.0, p.latencyMs(),
                costUsd, null, p.tenant(), p.taskType(), p.arm(), p.provenance(), 1.0, logPromptLength,
                p.composition(), PolicyRewardRequest.SIGNAL_COMPLETION, 0L,
                PolicyRewardRequest.DecisionContextDto.of(p.decisionContext()), semantics, context, p.decisionAtMs(),
                null);
    }

    /**
     * The reward a request actually reports, or null when its {@code reward} field is only a placeholder the learner
     * never applies: a ts2 retraction (it withdraws a rating, it scores nothing) and a ts2 RATE completion with no
     * quality component (recorded unapplied until its first rating). Neither may feed the per-arm reward stream or the
     * span's evaluation score - a stream of placeholder zeros reads as an arm failing.
     */
    static Double observedReward(PolicyRewardRequest request) {
        if (Boolean.TRUE.equals(request.retract())) {
            return null;
        }
        PolicyRewardRequest.RewardContextDto context = request.rewardContext();
        if (context != null && "rate".equals(context.composition())) {
            double qualityWeight = 0.0;
            for (String component : context.components().keySet()) {
                if (!RewardProperties.CONSUMPTION_COMPONENTS.contains(component)) {
                    qualityWeight += context.weights().getOrDefault(component, 0.0);
                }
            }
            if (qualityWeight <= 0) {
                return null;
            }
        }
        return request.reward();
    }

    static final String PRICE_DECLARED = "declared";
    static final String PRICE_FREE = "free";
    static final String PRICE_UNKNOWN = "unknown";

    /** A declared price of zero on both sides: a FREE model, which is a price - unlike an unknown one. */
    private static boolean isFree(RegistrySnapshot.ModelEntry e) {
        return e != null && (e.inputPer1k() == null || e.inputPer1k().signum() == 0)
                && (e.outputPer1k() == null || e.outputPer1k().signum() == 0);
    }

    /**
     * Why a completion's usage cannot price it (contract section 3, audit A3), or null when it can: none reported
     * ({@code no_usage}); a gateway estimate, which is not a provider's bill ({@code estimated_usage}); or counts that
     * are negative or whose cache breakdown does not add up to the prompt ({@code invalid_usage}) - never a favourable
     * reward from a number the provider did not stand behind.
     */
    static String usageProblem(Usage u) {
        if (u == null) {
            return "no_usage";
        }
        if (u.untrusted()) {
            // Native usage trust (20 Oct 2026): the provider reported usage that does not add up; its counts are the
            // gateway's conservative booking. A charge, never a measured cost: no cost and no token counts reach the
            // learner, whichever path (cache replay, coalesced delivery, late completion) carries it here. The learner's
            // closed vocabulary (policy-service schemas.py, unchanged) already has the reason: invalid_usage.
            return "invalid_usage";
        }
        if (Boolean.TRUE.equals(u.estimated())) {
            return "estimated_usage";
        }
        Integer uncached = u.uncachedPromptTokens();
        Integer read = u.cacheReadTokens();
        Integer write = u.cacheWriteTokens();
        if (u.promptTokens() < 0 || u.completionTokens() < 0 || (uncached != null && uncached < 0)
                || (read != null && read < 0) || (write != null && write < 0)) {
            return "invalid_usage";
        }
        if (uncached != null && (long) uncached + (read == null ? 0 : read) + (write == null ? 0 : write)
                != u.promptTokens()) {
            return "invalid_usage";
        }
        return null;
    }

    /** The provider half of an arm id ({@code provider:model}) - the deployment that actually served. */
    private static String providerOf(String arm) {
        return arm != null && arm.contains(":") ? arm.substring(0, arm.indexOf(':')) : null;
    }

    // ── Lifecycle: graceful, bounded drain ────────────────────────────────────

    @Override
    public void stop() {
        running = false;   // new offers now drop as reason=shutdown
        long deadline = System.currentTimeMillis() + drainTimeoutMs;
        while ((!queue.isEmpty() || delivering.get()) && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        consumer.interrupt();   // cuts an in-backoff retry; the loop counts the remainder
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
        // The consumer starts in the constructor; nothing to do here.
    }

    // ── Test seam (the awaitRewards pattern, generalized) ─────────────────────

    /** Deterministic drain for tests: waits until every ACCEPTED reward is delivered or dropped. */
    public void awaitIdle(Duration timeout) {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (settled.get() < enqueued.get() && System.currentTimeMillis() < deadline) {
            Thread.onSpinWait();
        }
    }
}
