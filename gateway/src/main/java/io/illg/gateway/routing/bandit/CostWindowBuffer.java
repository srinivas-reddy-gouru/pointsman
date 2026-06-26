package io.illg.gateway.routing.bandit;

import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Sliding-window percentile normalization for the cost reward signal.
 *
 * <p>Stores the last {@link #CAPACITY} observed costs in a ring buffer and produces a
 * {@code [0, 1]} score where 1 = cheapest observed and 0 = most expensive. This approach
 * (from the Router-R1 paper) is self-calibrating: it adapts to the actual cost distribution
 * of live traffic without any static configuration.
 *
 * <h2>Cold start</h2>
 * During the first {@link #WARM_THRESHOLD} observations the buffer is too sparse for reliable
 * percentiles, so {@link #score(double)} returns {@code 0.5} (neutral) rather than skewing
 * the composite reward with noisy estimates.
 *
 * <h2>Degenerate range</h2>
 * If p95 == p5 (all costs identical), {@code score} returns {@code 1.0} — cost is not a
 * differentiating signal here, so we don't penalise any arm.
 */
@Component
public class CostWindowBuffer {

    static final int CAPACITY        = 1000;
    static final int WARM_THRESHOLD  = 100;
    static final double NEUTRAL      = 0.5;

    private final ArrayDeque<Double> window = new ArrayDeque<>(CAPACITY + 1);
    private final ReentrantLock lock = new ReentrantLock();

    /** Records the actual USD cost of a completed (non-cached) provider call. */
    public void record(double costUsd) {
        if (costUsd <= 0) {
            return;   // cache hits and unpriced models produce 0; don't skew the buffer
        }
        lock.lock();
        try {
            if (window.size() >= CAPACITY) {
                window.pollFirst();
            }
            window.addLast(costUsd);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Returns a {@code [0, 1]} score for {@code actualCostUsd} relative to the observed
     * distribution.  Higher = cheaper relative to traffic.
     */
    public double score(double actualCostUsd) {
        lock.lock();
        try {
            if (window.size() < WARM_THRESHOLD) {
                return NEUTRAL;
            }
            double[] sorted = window.stream().mapToDouble(Double::doubleValue).sorted().toArray();
            double p5  = percentile(sorted, 5);
            double p95 = percentile(sorted, 95);

            if (p95 <= p5) {
                return 1.0;   // degenerate range — cost doesn't differentiate
            }
            double normalized = (actualCostUsd - p5) / (p95 - p5);
            return 1.0 - Math.max(0.0, Math.min(1.0, normalized));
        } finally {
            lock.unlock();
        }
    }

    int size() {
        lock.lock();
        try {
            return window.size();
        } finally {
            lock.unlock();
        }
    }

    private static double percentile(double[] sorted, int p) {
        int idx = (int) Math.ceil(p / 100.0 * sorted.length) - 1;
        return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
    }
}
