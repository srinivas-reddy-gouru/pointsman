package dev.pointsman.gateway.routing.bandit;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/**
 * The R4 exploration floor (docs/project/research/bandit-routing-research.md §R4, Technique 3): with probability
 * ε, pick a uniform-random arm instead of the Thompson draw — the backstop that guarantees a
 * drifted-then-recovered (or newly-good) arm is never permanently abandoned. A safeguard, not
 * the primary mechanism (decay + cap do the work); small by design. The research default was
 * ε = 0.01; this ships 0.05, INTERIM, because 0.01 was measured to starve the mechanisms it
 * backstops - a loser drew ~1 pull per 300 requests (1 to 6 across runs, which is noise, not a
 * sample), and Page-Hinkley cannot detect a change on an arm nobody pulls. 0.05 is a judgement
 * pending real traffic to size against, not a derived number. See docs/project/research/bandit-routing-research.md
 * for why the eventual fix is a per-arm minimum share rather than a global rate: a global ε is
 * DIVIDED by the candidate count, so it thins exactly as a deployment adds models;
 * 0 disables. Gateway-side by design: a sampling-time coin flip that never touches posteriors
 * or the parity-tested sampler math.
 */
@ConfigurationProperties(prefix = "pointsman.bandit.exploration")
public record ExplorationProperties(Double floor, Map<String, Double> tenants) {

    public ExplorationProperties {
        floor = floor == null ? 0.05 : floor;
        tenants = tenants == null ? Map.of() : tenants;
    }

    /** The effective floor for a tenant (override → default). */
    public double floorFor(String tenant) {
        Double override = tenant == null ? null : tenants.get(tenant);
        return override != null ? override : floor;
    }
}
