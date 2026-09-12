package dev.pointsman.gateway.routing.bandit;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.github.resilience4j.core.IntervalFunction;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;
import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.registry.ModelRegistry;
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
                                 dev.pointsman.gateway.routing.strategy.DecisionContext decisionContext) {
        boolean isFeedback() {
            return feedbackScore != null;
        }
    }

    /** What {@link #reportFeedback} needs to self-describe a late quality reward. The trace context
     *  makes even a minutes-late feedback reward land in the ORIGINATING request's trace. */
    private record CorrelationMemo(String samplingKey, String armId, String provenance,
                                   java.util.UUID ownerKeyId,   // NEW-1: the key that MADE this decision
                                   io.micrometer.tracing.TraceContext traceContext,
                                   dev.pointsman.gateway.routing.strategy.DecisionContext decisionContext) { }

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
        this.retry = Retry.of("policy-reward", RetryConfig.custom()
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
        // M-KEY-REDERIVED holds: the KEY is copied verbatim from the decision and never rebuilt.
        // What happens here is the reverse - the key is SPLIT into the parts the wire carries, so
        // the learner reassembles the identical key from (tenant, task_type, reward_composition).
        SamplingKey key = SamplingKey.parse(outcome.samplingKey());

        io.micrometer.tracing.TraceContext trace = tracing.captureContext();
        recentDecisions.put(outcome.decisionId(),
                new CorrelationMemo(outcome.samplingKey(), outcome.armId(), outcome.provenance(),
                        ownerKeyId, trace, outcome.decisionContext()));

        offer(new PendingReward(outcome.decisionId(), key.tenant(), key.taskType(),
                key.composition(), outcome.armId(),
                outcome.provenance(), latencyMs, model, usage, finishReason, null,
                outcome.candidateArms(), false, 0L, trace, outcome.decisionContext()));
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
                null, true, 0L, tracing.captureContext(), outcome.decisionContext()));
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
        return seal.seal(new DecisionEnvelope(outcome.decisionId(), outcome.samplingKey(),
                outcome.armId(), outcome.provenance(),
                trace == null ? null : trace.traceId(), trace == null ? null : trace.spanId(),
                trace != null && Boolean.TRUE.equals(trace.sampled()),
                System.currentTimeMillis()), ownerKeyId);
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
        String decisionId = DecisionEnvelope.looksLikeEnvelope(submitted)
                ? DecisionEnvelope.unverifiedDecisionId(submitted).orElse(submitted)
                : submitted;
        CorrelationMemo memo = recentDecisions.getIfPresent(decisionId);
        if (memo == null) {
            return correlateByEnvelope(submitted, decisionId, score, submitterKeyId);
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
        offer(new PendingReward(decisionId, key.tenant(), key.taskType(), key.composition(),
                memo.armId(), memo.provenance(), 0L, null, null, null, score, null, false,
                feedbackRevision(),
                memo.traceContext(),     // the ORIGINATING request's trace, not the feedback call's
                memo.decisionContext()));   // F03: the context it was decided with
        return true;
    }

    /** The memo missed: another instance decided this. Verify what the rating carried (M-2). */
    private boolean correlateByEnvelope(String submitted, String decisionId, double score,
                                        java.util.UUID submitterKeyId) {
        DecisionEnvelopeSeal seal = envelopeSeal;
        DecisionEnvelopeSeal.Opened opened = seal == null
                ? new DecisionEnvelopeSeal.Opened(DecisionEnvelopeSeal.Verdict.NOT_AN_ENVELOPE, null)
                : seal.open(submitted, submitterKeyId);
        switch (opened.verdict()) {
            case OK -> {
                DecisionEnvelope envelope = opened.envelope();
                SamplingKey key = SamplingKey.parse(envelope.samplingKey());
                offer(new PendingReward(envelope.decisionId(), key.tenant(), key.taskType(),
                        key.composition(), envelope.armId(), envelope.provenance(), 0L, null, null,
                        null, score, null, false, feedbackRevision(),
                        tracing.contextFrom(envelope.traceId(), envelope.spanId(), envelope.sampled()),
                        // the v1 envelope carries no context; a rating landing on an instance that
                        // did not decide arrives without it (F03 capture half, recorded as a gap)
                        null));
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

    /**
     * The revision of a rating (R6): the wall clock at submission, in milliseconds. It has to be
     * comparable ACROSS instances, because behind a balancer the second rating of a decision lands
     * on a different instance than the first with probability (N-1)/N, and a per-instance counter
     * would make every instance's first rating "revision 1". Two ratings of one decision in the
     * same millisecond with different scores are the one shape this cannot order; the learner
     * refuses the second as a conflict and the bounded retry drops it, counted.
     *
     * <p>The memo is deliberately NOT invalidated after a rating: a re-submitted rating is a
     * revision that replaces the earlier one at the learner, and invalidating the memo would make
     * a change of mind from the deciding instance uncorrelatable for a bare decision id.
     */
    private static long feedbackRevision() {
        return System.currentTimeMillis();
    }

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
            if (p.arm() != null) {
                io.micrometer.core.instrument.DistributionSummary
                        .builder("gateway.bandit.reward.observed")
                        .tag("arm", p.arm())
                        .description("Composed rewards per arm — windowed rate change is the drift proxy")
                        .register(meters)
                        .record(request.reward());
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
                dev.pointsman.gateway.observability.GatewayTracing.tag(span, "gen_ai.evaluation.name", "bandit_reward");
                dev.pointsman.gateway.observability.GatewayTracing.tag(span, "gen_ai.evaluation.score.value",
                        String.format(java.util.Locale.ROOT, "%.4f", request.reward()));
                retry.executeRunnable(() -> policyClient.rewardOrThrow(request));
            });
            delivered.increment();
        } catch (Exception e) {
            dropped("retries_exhausted", p.provenance()).increment();
            log.debug("[bandit] reward dropped after bounded retries: decisionId={} ({})",
                    p.decisionId(), e.getMessage());
        }
    }

    private PolicyRewardRequest buildRequest(PendingReward p) {
        if (p.isFeedback()) {
            // R2: the observed feedback joins the decision log regardless of learner delivery —
            // OPE cares about the reward that HAPPENED, not whether the learner received it.
            if (decisionLogger != null) {
                decisionLogger.recordFeedback(p.decisionId(), p.feedbackScore());
            }
            // THE WEIGHT TRAVELS WITH THE EVENT. Feedback arrives long after the request-time
            // reward was composed and sent, so it cannot join that composition - it goes as its
            // own event carrying the weight it WOULD have had in it. Without this the configured
            // explicit weight applies to nothing on the live path: two equal events, and a
            // provider that is fast, well-formed and CONFIDENTLY WRONG earns a perfect
            // request-time score that one contradicting rating exactly cancels, forever. That is
            // the most dangerous failure mode in model routing, and it was structurally
            // unlearnable. (Cost, stated at ThompsonSampler.update: a pseudocount narrows the
            // posterior as well as moving it.)
            watchQualitySignal(p.taskType(), true);
            return new PolicyRewardRequest(p.decisionId(), p.feedbackScore(), 0L, 0.0,
                    p.feedbackScore(), p.tenant(), p.taskType(), p.arm(), p.provenance(),
                    rewardComputer.lateExplicitWeight(p.taskType()), null,
                    p.composition(), PolicyRewardRequest.SIGNAL_FEEDBACK, p.revision(),
                    // F03: the context arrives; log_prompt_length stays null so the learner's
                    // LinTS handling of a rating is unchanged until R7 is ruled
                    PolicyRewardRequest.DecisionContextDto.of(p.decisionContext()));
        }
        if (p.failed()) {
            RewardComputer.RewardBreakdown floor = rewardComputer.compute(
                    RewardComputer.RewardSignals.failure(), p.tenant(), p.taskType());
            if (decisionLogger != null) {
                decisionLogger.recordReward(p.decisionId(), floor.reward(), 0L, 0.0,
                        floor.components(), p.arm());
            }
            return new PolicyRewardRequest(p.decisionId(), floor.reward(), 0L, 0.0,
                    null, p.tenant(), p.taskType(), p.arm(), p.provenance(), 1.0, null,
                    p.composition(), PolicyRewardRequest.SIGNAL_FAILURE, 0L,
                    PolicyRewardRequest.DecisionContextDto.of(p.decisionContext()));   // F03, same rule
        }
        int prompt     = p.usage() != null ? p.usage().promptTokens()     : 0;
        int completion = p.usage() != null ? p.usage().completionTokens() : 0;
        BigDecimal cost = registry.snapshot().cost(p.model(), prompt, completion);
        // An unpriced arm prices as ZERO here and teaches the learner it is free (filed under
        // cost and pricing; the STRATEGY excludes it, the reward still does not). Not fixed by
        // this slice, which changes no behaviour - but counted, so it is no longer silent.
        var entry = registry.snapshot().entry(p.model());
        if (entry == null || entry.inputPer1k() == null || entry.outputPer1k() == null) {
            Counter.builder("pointsman.bandit.reward.unpriced_arm")
                    .description("Rewards computed for an arm with no declared price, which the "
                            + "cost component scores as free")
                    .tag("model", p.model())
                    .register(meters)
                    .increment();
        }
        // R3 relative cost: the candidate set's hypothetical costs at THIS request's token counts.
        java.util.List<Double> candidateCosts = null;
        if (p.candidateArms() != null && p.candidateArms().size() >= 2) {
            candidateCosts = p.candidateArms().stream()
                    .map(arm -> arm.contains(":") ? arm.substring(arm.indexOf(':') + 1) : arm)
                    .map(m -> registry.snapshot().cost(m, prompt, completion).doubleValue())
                    .toList();
        }
        // R3 Layer-4 hook: the judge fires only when a scorer bean exists, the tenant/operator
        // enabled it, AND the unbiased sampling gate admits this request (it costs a model call —
        // never on every request). Runs HERE on the reward consumer thread, off every hot path.
        Double judgeScore = null;
        if (judgeScorer.isPresent() && rewardProps.judge().enabled()
                && java.util.concurrent.ThreadLocalRandom.current().nextDouble() < rewardProps.judge().sampleRate()) {
            judgeScore = judgeScorer.get().score(p.model(), p.taskType()).orElse(null);
        }
        RewardComputer.RewardBreakdown breakdown = rewardComputer.compute(
                new RewardComputer.RewardSignals(false, p.latencyMs(), p.finishReason(),
                        p.usage() != null ? p.usage().promptTokens() : null,
                        p.usage() != null ? p.usage().completionTokens() : null,
                        cost.doubleValue(), candidateCosts, null, judgeScore),
                p.tenant(), p.taskType());
        watchQualitySignal(p.taskType(), judgeScore != null);
        if (!breakdown.present()) {
            // No quality component was observed at all, under a composition whose numerator IS
            // quality. There is no rate to report and both fillings are dishonest (see
            // RewardComposition). Nothing is delivered and nothing joins the decision log: a null
            // reward column reads as "not observed", which is the truth. Counted, never silent.
            noQualitySignal.increment();
            log.debug("[bandit] no reward for decisionId={}: composition needs a quality signal "
                    + "and none was observed (provider returned no usage?)", p.decisionId());
            return null;
        }
        if (decisionLogger != null) {
            // p.arm() is the SERVED arm (the withArm re-based outcome) - the divergence column.
            decisionLogger.recordReward(p.decisionId(), breakdown.reward(), p.latencyMs(),
                    cost.doubleValue(), breakdown.components(), p.arm());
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
            logPromptLength = prompt > 0 ? Math.log(prompt) : null;
        }
        return new PolicyRewardRequest(p.decisionId(), breakdown.reward(), p.latencyMs(),
                cost.doubleValue(), null, p.tenant(), p.taskType(), p.arm(), p.provenance(),
                1.0,   // the request-time reward IS the composition - it carries no extra weight
                logPromptLength, p.composition(), PolicyRewardRequest.SIGNAL_COMPLETION, 0L,
                PolicyRewardRequest.DecisionContextDto.of(p.decisionContext()));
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
