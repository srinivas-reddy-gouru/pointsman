package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.core.limit.LimitRule;
import dev.pointsman.gateway.core.limit.PlatformCeiling;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * The configured platform ceilings, synthesized ONCE at construction from
 * {@link RateLimitProperties} via {@link PlatformCeiling#rulesFrom} - so a configured ceiling
 * arrives at the flip as a rule instead of quietly ceasing to be enforced, and an unfaithful
 * mapping (a budget ceiling under a non-day window) refuses startup right here, loudly, naming
 * the property. Existence tracks configuration by construction: no rows, no sync, no phantom
 * ceiling to forget to delete.
 *
 * <h2>Two notes carried, deliberately filed together with their neighbours</h2>
 * <b>Disclosure:</b> the effective-configuration surface reads this captured snapshot with
 * {@code source = runtime-holder}, {@code mutability = boot}. It is deployment-owned policy
 * requiring restart, not a refreshed property target or proof of traffic enforcement. It travels
 * with configuration, never with tenant data or the export round-trip.
 *
 * <p><b>Clustering:</b> the one counter these rules produce is the exception already flagged in
 * the atomic reservation work ({@code LimitCountingShadow}'s key-distribution note): it is the
 * key that would NOT fit organisation-based hash-tag grouping if the store were ever clustered.
 * The two notes belong together - whoever re-keys for cluster meets this counter first.
 */
@Component
public class PlatformCeilingRules {

    private final List<LimitRule> rules;

    public PlatformCeilingRules(RateLimitProperties properties) {
        this.rules = PlatformCeiling.rulesFrom(properties.getGlobalRpm(), properties.getGlobalTpm(),
                properties.getGlobalBudgetMicros(), properties.getBudgetWindowMillis());
    }

    /** The synthesized ceiling rules - empty when nothing is configured. */
    public List<LimitRule> rules() {
        return rules;
    }
}
