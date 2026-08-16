package dev.pointsman.gateway.ratelimit;

import dev.pointsman.gateway.core.limit.DefaultKeyCeiling;
import dev.pointsman.gateway.core.limit.LimitRule;
import dev.pointsman.gateway.tenancy.AuthProperties;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * The configured default-key limits, synthesized ONCE at construction via
 * {@link DefaultKeyCeiling#rulesFrom} - so the anonymous consumer's caps arrive at the column
 * deletion as rules instead of standing on the flip's column fallback. An unfaithful mapping
 * (a default-key budget under a non-day window) refuses startup right here, naming the property.
 *
 * <p>These rules apply ONLY to the anonymous bundle (the counting path appends them when the
 * request's identity has no credential - the one bundle constructed without a key id, by
 * {@code SecurityConfig.anonIdentity}). An authenticated key never meets them.
 */
@Component
public class DefaultKeyCeilingRules {

    private final List<LimitRule> rules;

    public DefaultKeyCeilingRules(AuthProperties auth, RateLimitProperties ratelimit) {
        AuthProperties.DefaultKey config = auth == null ? null : auth.defaultKey();
        this.rules = config == null
                ? List.of()
                : DefaultKeyCeiling.rulesFrom(config.rateLimitRpm(), config.rateLimitTpm(),
                        config.budgetUsd(), ratelimit.getBudgetWindowMillis());
    }

    /** The synthesized default-key rules - empty when nothing is configured. */
    public List<LimitRule> rules() {
        return rules;
    }
}
