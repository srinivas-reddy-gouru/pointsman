package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.routing.strategy.RouteCandidate;

import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * REQ-S7-01/02 — the DEPRECATED-model selection penalty, as a per-arm weight function the bandit
 * samplers apply <b>around</b> their (parity-tested) draw. It is <b>selection-time policy, never a
 * reward term</b> (REQ-S7-01): the posteriors/state are untouched, so un-deprecating a model reverses
 * its deprioritization instantly with no re-learning, and lifecycle can never be laundered into learned
 * reward (inv. 10).
 *
 * <p>The weight is {@code penalty} for a DEPRECATED arm and {@code 1.0} otherwise. It <b>deprioritizes,
 * never excludes</b> (RT-1): the factor is clamped to {@code (0, 1]}, so even a misconfigured
 * non-positive penalty keeps a tiny positive weight — a sole deprecated arm still serves (its weighted
 * score still beats −∞). A weight of 1.0 for every arm (nothing deprecated) is a no-op, so the samplers'
 * parity gates are unaffected.
 */
final class DeprecationPenalty {

    /** The floor keeps the penalty strictly positive — RT-1's "never exclude", even at a 0 config. */
    private static final double MIN_WEIGHT = 1e-6;

    private DeprecationPenalty() { }

    static Function<String, Double> selectionWeight(List<RouteCandidate> candidates, double penalty) {
        Set<String> deprecated = candidates.stream()
                .filter(RouteCandidate::deprecated)
                .map(RouteCandidate::id)
                .collect(Collectors.toSet());
        if (deprecated.isEmpty()) {
            return arm -> 1.0;   // nothing to penalize → exact no-op (parity-identical)
        }
        double weight = Math.min(1.0, Math.max(MIN_WEIGHT, penalty));
        return armId -> deprecated.contains(armId) ? weight : 1.0;
    }
}
