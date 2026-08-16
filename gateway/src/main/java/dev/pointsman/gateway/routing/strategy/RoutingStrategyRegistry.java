package dev.pointsman.gateway.routing.strategy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.context.config.annotation.RefreshScope;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Resolves a strategy name (from per-group config, or the global default) to its {@link RoutingStrategy}
 * bean. All strategies are auto-discovered via Spring's {@code List<RoutingStrategy>} injection, so a new
 * rung on the ladder is added simply by creating a {@code @Component} — the same plug-and-play pattern
 * the cache and guardrails use.
 *
 * <p>An unknown or absent name resolves to the configured default ({@code pointsman.routing.default-strategy},
 * itself defaulting to {@code weighted-random}), so a typo degrades to a safe strategy rather than failing.
 */
@Component
@RefreshScope
public class RoutingStrategyRegistry {

    private static final Logger log = LoggerFactory.getLogger(RoutingStrategyRegistry.class);

    private final Map<String, RoutingStrategy> byName;
    private final RoutingStrategy defaultStrategy;

    public RoutingStrategyRegistry(List<RoutingStrategy> strategies,
                                   @Value("${pointsman.routing.default-strategy:weighted-random}") String defaultName) {
        this.byName = strategies.stream()
                .collect(Collectors.toUnmodifiableMap(RoutingStrategy::name, Function.identity()));

        RoutingStrategy resolved = byName.get(defaultName);
        if (resolved == null) {
            resolved = byName.getOrDefault(WeightedRandomStrategy.NAME, strategies.get(0));
            log.warn("Configured default routing strategy '{}' not found; using '{}'. Available: {}",
                    defaultName, resolved.name(), byName.keySet());
        }
        this.defaultStrategy = resolved;
        log.info("RoutingStrategyRegistry loaded {}; default='{}'", byName.keySet(), defaultStrategy.name());
    }

    /** The strategy for the given name, or the default for {@code null}/unknown names. */
    public RoutingStrategy get(String name) {
        if (name == null || name.isBlank()) {
            return defaultStrategy;
        }
        RoutingStrategy strategy = byName.get(name);
        if (strategy == null) {
            log.warn("Unknown routing strategy '{}'; using default '{}'", name, defaultStrategy.name());
            return defaultStrategy;
        }
        return strategy;
    }

    public RoutingStrategy getDefault() {
        return defaultStrategy;
    }
}
