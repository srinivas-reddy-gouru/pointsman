package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.Requirements;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * REQ-S4-01/03/05 — the affordability filter: reduce a RouteSet's eligible candidates to
 * {@code E$(r) = E(r) ∩ { model : estCost(model, r) ≤ tightest remaining balance }}, cheapest-first.
 *
 * <p>Pure and best-effort by design (REQ-S4-02): it reads a point-in-time remaining balance and avoids
 * obviously-doomed picks, but the atomic reserve is the real gate — so a candidate that survives the
 * filter can still lose the reserve race (B-1), which the ladder handles. Because the filter can only
 * ERR by letting an unaffordable model through (never by wrongly excluding an affordable one), it never
 * turns an affordable request into a false 402.
 *
 * <p><b>Conservative for image/tool (B-5, REQ-S4-03):</b> image tiles and tool schemas add
 * hard-to-predict tokens, so those requests price at {@code × pointsman.budget.image-estimate-multiplier}.
 * Over-estimating is the safe direction for a money gate (symmetric with reserving the max); an
 * under-estimate would repeatedly pick a first model that can't afford (B-1 catches it, but wastes a hop).
 */
@Component
public class AffordabilityFilter {

    private final BigDecimal imageMultiplier;

    public AffordabilityFilter(
            @Value("${pointsman.budget.image-estimate-multiplier:1.5}") BigDecimal imageMultiplier) {
        this.imageMultiplier = imageMultiplier == null ? BigDecimal.ONE : imageMultiplier;
    }

    /** The effective image multiplier - post-null-coalesce, so a projection reading this shows
     *  the number the gate prices with rather than the one that was configured. */
    public BigDecimal imageMultiplier() {
        return imageMultiplier;
    }

    /**
     * The affordable subset of {@code candidates}, cheapest-first. When {@code tightestRemaining} is empty
     * (no level is budget-capped) the candidate set is returned unchanged — no filtering.
     */
    public List<RouteCandidate> affordable(List<RouteCandidate> candidates, Requirements requirements,
                                           RegistrySnapshot snapshot, long estPromptTokens,
                                           long estOutputTokens, Optional<BigDecimal> tightestRemaining) {
        if (tightestRemaining.isEmpty()) {
            return List.copyOf(candidates);   // unlimited — no filtering
        }
        BigDecimal remaining = tightestRemaining.get();
        return candidates.stream()
                .filter(c -> estCost(c.model(), requirements, snapshot, estPromptTokens, estOutputTokens)
                        .compareTo(remaining) <= 0)
                .sorted(Comparator.comparing(
                        c -> estCost(c.model(), requirements, snapshot, estPromptTokens, estOutputTokens)))
                .toList();
    }

    /**
     * The estimated cost of serving {@code r} on {@code model} — the SAME value the reserve uses (so the
     * filter and the gate agree). Unpriced models cost {@code ZERO} (a deliberately-free local model is
     * always affordable). Image/tool requests carry the conservative multiplier.
     */
    public BigDecimal estCost(String model, Requirements requirements, RegistrySnapshot snapshot,
                              long estPromptTokens, long estOutputTokens) {
        BigDecimal base = snapshot != null && snapshot.isPriced(model)
                ? snapshot.cost(model, (int) estPromptTokens, (int) estOutputTokens)
                : BigDecimal.ZERO;
        return conservative(requirements) ? base.multiply(imageMultiplier) : base;
    }

    /** Image (non-text modality present) or tool-bearing requests get the conservative over-estimate. */
    private static boolean conservative(Requirements requirements) {
        return requirements != null
                && (!requirements.inputModalities().isEmpty() || requirements.tools());
    }
}
