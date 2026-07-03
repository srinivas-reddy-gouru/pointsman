package io.illg.gateway.routing.bandit;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Map;

/**
 * The R4 exploration floor (docs/bandit-routing-research.md §R4, Technique 3): with probability
 * ε, pick a uniform-random arm instead of the Thompson draw — the backstop that guarantees a
 * drifted-then-recovered (or newly-good) arm is never permanently abandoned. A safeguard, not
 * the primary mechanism (decay + cap do the work); small by design. Research default ε = 0.01;
 * 0 disables. Gateway-side by design: a sampling-time coin flip that never touches posteriors
 * or the parity-tested sampler math.
 */
@ConfigurationProperties(prefix = "illg.bandit.exploration")
public record ExplorationProperties(Double floor, Map<String, Double> tenants) {

    public ExplorationProperties {
        floor = floor == null ? 0.01 : floor;
        tenants = tenants == null ? Map.of() : tenants;
    }

    /** The effective floor for a tenant (override → default). */
    public double floorFor(String tenant) {
        Double override = tenant == null ? null : tenants.get(tenant);
        return override != null ? override : floor;
    }
}
