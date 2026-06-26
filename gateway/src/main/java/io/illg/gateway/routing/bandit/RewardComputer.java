package io.illg.gateway.routing.bandit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Computes the composite {@code [0, 1]} reward sent to the policy service after each
 * provider response.
 *
 * <h2>Formula</h2>
 * <pre>
 * reward = 0.40 × latency_score
 *        + 0.35 × cost_score
 *        + 0.25 × stop_score
 * </pre>
 *
 * <ul>
 *   <li><b>latency_score</b> = {@code max(0, 1 − actual_ms / slo_ms)}.
 *       Linear decay from 1.0 at 0ms to 0.0 at the SLO ceiling.  Any response
 *       slower than the SLO scores 0, never negative.</li>
 *   <li><b>cost_score</b> = sliding-window percentile from {@link CostWindowBuffer};
 *       {@code 0.5} during cold start (< 100 samples).</li>
 *   <li><b>stop_score</b> = {@code 1.0} when {@code finish_reason = "stop"} (natural
 *       completion); {@code 0.0} for {@code "length"} (truncated) or any other value.</li>
 * </ul>
 *
 * <h2>Configuration</h2>
 * <pre>
 * illg.bandit.slo-ms: 2000   # default; the latency target in milliseconds
 * </pre>
 */
@Component
public class RewardComputer {

    static final double W_LATENCY  = 0.40;
    static final double W_COST     = 0.35;
    static final double W_STOP     = 0.25;

    private final long sloMs;
    private final CostWindowBuffer costBuffer;

    public RewardComputer(
            @Value("${illg.bandit.slo-ms:2000}") long sloMs,
            CostWindowBuffer costBuffer) {
        this.sloMs      = sloMs;
        this.costBuffer = costBuffer;
    }

    /**
     * @param latencyMs    wall-clock milliseconds from request to response
     * @param costUsd      actual cost for this request (0 for unpriced / cache hits)
     * @param finishReason provider finish_reason string ({@code "stop"}, {@code "length"}, etc.)
     * @return composite reward in {@code [0, 1]}
     */
    public double compute(long latencyMs, double costUsd, String finishReason) {
        double latencyScore = Math.max(0.0, 1.0 - (double) latencyMs / sloMs);
        double costScore    = costBuffer.score(costUsd);
        double stopScore    = "stop".equals(finishReason) ? 1.0 : 0.0;
        return W_LATENCY * latencyScore + W_COST * costScore + W_STOP * stopScore;
    }
}
