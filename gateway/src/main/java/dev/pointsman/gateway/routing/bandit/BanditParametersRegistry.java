package dev.pointsman.gateway.routing.bandit;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Holds the current {@link BanditParameters} snapshot and keeps it fresh by POLLING the policy
 * service off the hot path (WP3 1b's distribution mechanism: the writer is the background
 * learner, staleness is soft — seconds-stale posteriors are sampling-indistinguishable from
 * fresh — so a poll over the existing HTTP channel beats adding Redis to the learning loop).
 *
 * <h2>Failure semantics (fail-static, like every snapshot in this gateway)</h2>
 * <ul>
 *   <li>Never fetched (policy down at startup): {@link #current()} is null and the sampler uses
 *       the Beta(1,1) cold-start prior for every arm — serves, never blocks, never fails.</li>
 *   <li>Learner dies mid-life: the last snapshot keeps serving; only learning stops. The
 *       {@code gateway.bandit.params.age.seconds} gauge climbing is the dashboard fact that
 *       learning has stalled (the registry-version-gauge pattern).</li>
 *   <li>Recovery: the next successful poll swaps the fresh snapshot in atomically.</li>
 * </ul>
 * Transitions log once per state change — a dead learner is one WARN, not one per poll.
 */
@Component
@ConditionalOnProperty(name = "pointsman.bandit.enabled", havingValue = "true")
public class BanditParametersRegistry {

    private static final Logger log = LoggerFactory.getLogger(BanditParametersRegistry.class);

    private final PolicyClient policyClient;
    private final AtomicReference<BanditParameters> current = new AtomicReference<>();
    private final AtomicLong lastSuccessMs = new AtomicLong(-1);
    private final Counter fetchFailures;
    private final Counter versionRegressions;
    private volatile boolean pollingDegraded = false;
    /** The reward composition every key this gateway names is tagged with (see {@link #samplingKey}). */
    private final RewardComposition composition;

    @org.springframework.beans.factory.annotation.Autowired
    public BanditParametersRegistry(PolicyClient policyClient, MeterRegistry meters,
                                    RewardCompositionProperties composition) {
        this(policyClient, meters, composition == null
                ? RewardComposition.ADDITIVE : composition.active());
    }

    /** The default-composition shape - call sites that predate the switch. */
    public BanditParametersRegistry(PolicyClient policyClient, MeterRegistry meters) {
        this(policyClient, meters, RewardComposition.ADDITIVE);
    }

    public BanditParametersRegistry(PolicyClient policyClient, MeterRegistry meters,
                                    RewardComposition composition) {
        this.composition = composition == null ? RewardComposition.ADDITIVE : composition;
        this.policyClient = policyClient;
        this.fetchFailures = Counter.builder("gateway.bandit.params.fetch.failures")
                .description("Parameter polls that failed (learner unreachable or bad payload)")
                .register(meters);
        this.versionRegressions = Counter.builder("gateway.bandit.params.version.regressions")
                .description("Polls whose parameter version was LOWER than the one held: the learner restarted "
                        + "without its state (a lost or replaced volume) and learned posteriors reset to priors")
                .register(meters);
        Gauge.builder("gateway.bandit.params.version", () -> {
                    BanditParameters p = current.get();
                    return p == null ? -1 : p.version();
                })
                .description("Version of the currently-held bandit parameters (-1 = none yet)")
                .register(meters);
        Gauge.builder("gateway.bandit.params.age.seconds", () -> {
                    long at = lastSuccessMs.get();
                    return at < 0 ? -1 : (System.currentTimeMillis() - at) / 1000.0;
                })
                .description("Seconds since bandit parameters were last fetched successfully "
                        + "(-1 = never; climbing while the learner is down = learning stalled)")
                .register(meters);
        if (policyClient != null) {
            registerHistoryGauges(meters);
        }
    }

    /** The snapshot the hot path samples from; null until the first successful fetch. */
    public java.util.Map<String,Object> observationReadiness() {
        long at=lastSuccessMs.get();var p=current.get();
        return java.util.Map.of("source","gateway-held learner snapshot", "version",p==null?-1:p.version(),"lastSuccessAgeMs",at<0?-1:System.currentTimeMillis()-at,"pollingDegraded",pollingDegraded,"learnerSettings","deployment-owned; no authenticated sanitized settings source");
    }

    public BanditParameters current() {
        return current.get();
    }

    /**
     * The key naming this (tenant, taskType) workload's posterior IN THE DOCUMENT THIS REGISTRY
     * HOLDS - the one seam every sampler, advisor and reward must go through.
     *
     * <p>It lives here rather than in each strategy because the key is not a formatting choice:
     * it indexes the published parameter document, and a sampler that names a key the learner
     * does not publish falls silently to the cold-start prior forever. The composition tag makes
     * that hazard real (a rate-composition learner publishes rate-tagged keys), so the one thing
     * that must never diverge is owned by the one bean all three readers already inject.
     */
    public String samplingKey(String tenant, String taskType) {
        return SamplingKey.compose(tenant, taskType, composition);
    }

    /** The composition this gateway tags its keys with - disclosed on the belief surface. */
    public RewardComposition composition() {
        return composition;
    }

    /** The decision-envelope validity this gateway honours ratings for (see {@code DecisionEnvelopeSeal}). */
    @org.springframework.beans.factory.annotation.Value("${pointsman.bandit.decision-memory-ttl-min:15}")
    private long decisionMemoryTtlMin = 15;
    private volatile boolean historyWindowShort = false;
    private volatile boolean historyNearlyFull = false;

    /**
     * Phase 4: the learner's history window must cover this gateway's envelope validity, or an authentic late rating
     * arrives after its decision's identities were compacted and is refused ({@code outside_history_window}). The
     * learner states the validity it assumes; a gateway honouring LONGER envelopes says so, once per transition, and
     * the condition stays visible on {@code gateway.bandit.learner.history.window_short}.
     */
    private void checkHistory(PolicyClient.LearnerHistory h) {
        long gatewayTtlMs = decisionMemoryTtlMin * 60_000L;
        boolean shortWindow = gatewayTtlMs > h.envelopeTtlMs() || gatewayTtlMs > h.windowMs();
        if (shortWindow && !historyWindowShort) {
            log.warn("Learner history window ({} ms, assuming envelope validity {} ms) is SHORTER than this gateway's "
                            + "decision-envelope validity ({} ms): late ratings may be refused outside_history_window. "
                            + "Raise BANDIT_HISTORY_WINDOW_S / BANDIT_HISTORY_ENVELOPE_TTL_S on the learner, or lower "
                            + "pointsman.bandit.decision-memory-ttl-min.", h.windowMs(), h.envelopeTtlMs(), gatewayTtlMs);
        }
        historyWindowShort = shortWindow;
        boolean nearlyFull = h.utilization() >= 0.8;
        if (nearlyFull && !historyNearlyFull) {
            log.warn("Learner history is {}% full ({} of {} ts2 events inside its window): learning will be refused "
                    + "history_full_within_window when it fills. See the learning-history runbook.",
                    Math.round(h.utilization() * 100), h.ts2Events(), h.ts2Limit());
        }
        historyNearlyFull = nearlyFull;
    }

    private void registerHistoryGauges(MeterRegistry meters) {
        Gauge.builder("gateway.bandit.learner.history.utilization",
                        () -> policyClient.lastHistory().map(PolicyClient.LearnerHistory::utilization).orElse(-1.0))
                .description("Share of the learner's ts2 history budget in use (-1 = not published)").register(meters);
        Gauge.builder("gateway.bandit.learner.history.events",
                        () -> policyClient.lastHistory().map(h -> (double) h.ts2Events()).orElse(-1.0))
                .description("ts2 events the learner retains inside its history window (-1 = not published)")
                .register(meters);
        Gauge.builder("gateway.bandit.learner.history.window_short", () -> historyWindowShort ? 1 : 0)
                .description("1 when the learner's history window is shorter than this gateway's envelope validity")
                .register(meters);
    }

    @Scheduled(fixedDelayString = "${pointsman.bandit.params-poll-ms:10000}")
    void poll() {
        Optional<BanditParameters> fetched = policyClient.fetchParameters();
        if (fetched.isPresent()) {
            policyClient.lastHistory().ifPresent(this::checkHistory);
            BanditParameters held = current.getAndSet(fetched.get());
            // Q04.20 (v1 qualification gate 4): versions only ever rise on one learner store, so a LOWER one means the
            // learner came back without its state. It is still adopted - the learner is authoritative, and a replica
            // that kept a frozen snapshot would sample beliefs its rewards no longer train - but it resets every
            // learned posterior in routing, so it is counted and said rather than seen only as a falling gauge.
            if (held != null && fetched.get().version() < held.version()) {
                versionRegressions.increment();
                log.warn("Bandit parameter version went backwards from {} to {}: the learner restarted without its "
                                + "learned state (a lost or replaced volume). Adopting it; routing now samples from its "
                                + "priors. Restore the learner's volume from a backup to recover what was learned.",
                        held.version(), fetched.get().version());
            }
            lastSuccessMs.set(System.currentTimeMillis());
            if (pollingDegraded) {
                log.info("Bandit parameter polling recovered: version={}", fetched.get().version());
                pollingDegraded = false;
            }
        } else {
            fetchFailures.increment();
            if (!pollingDegraded) {
                BanditParameters held = current.get();
                log.warn("Bandit parameter poll failed — {} (in-process sampling continues; "
                                + "only learning is stalled)",
                        held == null ? "no parameters yet: sampling from uniform Beta(1,1) priors"
                                     : "serving from the last snapshot, version " + held.version());
                pollingDegraded = true;
            }
        }
    }

    /** Test seam: swap a snapshot in directly, exactly as a successful poll would. */
    public void swap(BanditParameters parameters) {
        current.set(parameters);
        lastSuccessMs.set(System.currentTimeMillis());
    }
}
