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
    private volatile boolean pollingDegraded = false;

    public BanditParametersRegistry(PolicyClient policyClient, MeterRegistry meters) {
        this.policyClient = policyClient;
        this.fetchFailures = Counter.builder("gateway.bandit.params.fetch.failures")
                .description("Parameter polls that failed (learner unreachable or bad payload)")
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
    }

    /** The snapshot the hot path samples from; null until the first successful fetch. */
    public BanditParameters current() {
        return current.get();
    }

    @Scheduled(fixedDelayString = "${pointsman.bandit.params-poll-ms:10000}")
    void poll() {
        Optional<BanditParameters> fetched = policyClient.fetchParameters();
        if (fetched.isPresent()) {
            current.set(fetched.get());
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
