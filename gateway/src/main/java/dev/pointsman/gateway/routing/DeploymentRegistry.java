package dev.pointsman.gateway.routing;

import org.springframework.stereotype.Component;

import java.util.OptionalDouble;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Live per-deployment routing signals — the shared foundation the health/metric-aware strategies read
 * (see {@code docs/project/design/routing-model.md} §R3). A "deployment" is one {@code (provider, model)} candidate,
 * keyed by its {@code RouteCandidate.id()} (e.g. {@code "openai:gpt-4o-mini"}).
 *
 * <p>Two signals today, both fed by {@code ModelRouter} as it executes a candidate:
 * <ul>
 *   <li><b>in-flight</b> — active concurrent requests, for the {@code least-busy} strategy;</li>
 *   <li><b>rolling latency</b> — an EWMA of recent call durations, for the {@code latency} strategy.</li>
 * </ul>
 *
 * <h2>Latency is recorded on success only</h2>
 * <p>A failed call's duration is meaningless for routing — worse, a provider that fails <em>fast</em>
 * would look the fastest and herd traffic onto itself (the exact latency-routing anti-pattern the design
 * calls out). So {@link #finished} always releases the in-flight slot but only folds the duration into
 * the EWMA when the call succeeded.
 *
 * <h2>Concurrency</h2>
 * <p>Per-deployment state is created on demand and updated under a tiny per-deployment lock; the map is
 * a {@link ConcurrentHashMap}. Reads never block writers meaningfully and return sane defaults for a
 * deployment that has served no traffic yet (zero in-flight, empty latency).
 */
@Component
public class DeploymentRegistry {

    /** Shipped EWMA smoothing factor: a new sample contributes 30%, recent history 70%.
     *  Wired from {@code pointsman.routing.latency-ewma-alpha} since 2026-09-02. */
    static final double DEFAULT_ALPHA = 0.3;

    private final double alpha;

    /** The shipped smoothing. */
    public DeploymentRegistry() {
        this(DEFAULT_ALPHA);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DeploymentRegistry(@org.springframework.beans.factory.annotation.Value("${pointsman.routing.latency-ewma-alpha:0.3}") double alpha) {
        if (!(alpha > 0.0) || alpha > 1.0) {
            throw new IllegalArgumentException("pointsman.routing.latency-ewma-alpha must be in (0, 1], was " + alpha);
        }
        this.alpha = alpha;
    }

    public double alpha() {
        return alpha;
    }

    private final ConcurrentHashMap<String, Deployment> deployments = new ConcurrentHashMap<>();

    /** Marks a request as dispatched to {@code deploymentId} — increments its in-flight count. */
    public void started(String deploymentId) {
        deployment(deploymentId).inFlight.incrementAndGet();
    }

    /**
     * Marks a request to {@code deploymentId} as complete: always releases the in-flight slot, and folds
     * {@code latencyMillis} into the rolling latency only when {@code success} (see class note).
     */
    public void finished(String deploymentId, long latencyMillis, boolean success) {
        Deployment d = deployment(deploymentId);
        // Clamp at zero: in correct usage every finish matches a prior start, but a stray/double finish
        // must never drive the count negative — that would make least-busy prefer this deployment forever.
        d.inFlight.updateAndGet(n -> n > 0 ? n - 1 : 0);
        if (success) {
            d.recordLatency(latencyMillis, alpha);
        }
    }

    /** Active concurrent requests for {@code deploymentId} ({@code 0} if it has none / is unknown). */
    public int inFlight(String deploymentId) {
        Deployment d = deployments.get(deploymentId);
        return d == null ? 0 : d.inFlight.get();
    }

    /** Rolling (EWMA) latency in ms for {@code deploymentId}, or empty if it has no successful samples. */
    public OptionalDouble latencyMillis(String deploymentId) {
        Deployment d = deployments.get(deploymentId);
        return d == null ? OptionalDouble.empty() : d.latency();
    }

    private Deployment deployment(String id) {
        return deployments.computeIfAbsent(id, k -> new Deployment());
    }

    /** Mutable per-deployment counters. {@code inFlight} is lock-free; latency updates take the monitor. */
    private static final class Deployment {
        final AtomicInteger inFlight = new AtomicInteger();
        private double ewmaMillis = Double.NaN;   // NaN = no successful sample yet
        private long samples = 0;

        synchronized void recordLatency(long millis, double alpha) {
            ewmaMillis = Double.isNaN(ewmaMillis) ? millis : alpha * millis + (1 - alpha) * ewmaMillis;
            samples++;
        }

        synchronized OptionalDouble latency() {
            return samples == 0 ? OptionalDouble.empty() : OptionalDouble.of(ewmaMillis);
        }
    }
}
