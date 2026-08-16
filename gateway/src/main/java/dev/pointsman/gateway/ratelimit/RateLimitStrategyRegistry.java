package dev.pointsman.gateway.ratelimit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Resolves the config-selected {@link RateLimitStrategy} by name. This is the interface seam that keeps
 * the orchestrator / dimension layer decoupled from concrete strategies (and from {@code
 * RedisScriptExecutor}): callers ask for a strategy <em>by name</em>, never {@code new}-up a concretion.
 */
@Component
@ConditionalOnProperty(name = "pointsman.redis.enabled", havingValue = "true")
public class RateLimitStrategyRegistry {

    private final Map<String, RateLimitStrategy> byName;
    private final RateLimitStrategy defaultStrategy;

    public RateLimitStrategyRegistry(List<RateLimitStrategy> strategies,
                                     @Value("${pointsman.ratelimit.strategy:token-bucket}") String defaultName) {
        this.byName = strategies.stream()
                .collect(Collectors.toUnmodifiableMap(RateLimitStrategy::name, Function.identity()));
        RateLimitStrategy resolved = byName.get(defaultName);
        if (resolved == null) {
            throw new IllegalStateException(
                    "Unknown default rate-limit strategy '" + defaultName + "'; known: " + byName.keySet());
        }
        this.defaultStrategy = resolved;
    }

    /** The strategy for {@code name}, falling back to the configured default when unknown. */
    public RateLimitStrategy get(String name) {
        return byName.getOrDefault(name, defaultStrategy);
    }

    public RateLimitStrategy getDefault() {
        return defaultStrategy;
    }
}
