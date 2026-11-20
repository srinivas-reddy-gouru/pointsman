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
 * <h2>An unknown name REFUSES; an absent one degrades</h2>
 * A typo used to resolve to the default with a WARN, so a group configured {@code strategy: cost}
 * silently got weighted-random. It now refuses at construction - which is boot, and every config
 * refresh, since this bean is {@code @RefreshScope}d. A warning in a boot log is not a signal an
 * operator sees; that lesson is measured in this program, not assumed.
 *
 * <p>The distinction that makes the refusal safe: names are checked against
 * {@link RoutingStrategies}, a CLOSED vocabulary independent of which beans Spring wired.
 * {@code bandit} and {@code lints} are flag-gated, and {@code routing.yml} ships a live group
 * configured {@code strategy: bandit} - so with the flag off their beans are absent in production
 * and in every test context. Known-but-absent is a degradation and keeps the old WARN-and-default
 * behaviour; unknown is a typo and refuses. Conflating them would fail startup for every
 * deployment with that group configured and the flag unset.
 */
@Component
@RefreshScope
public class RoutingStrategyRegistry {

    private static final Logger log = LoggerFactory.getLogger(RoutingStrategyRegistry.class);

    private final Map<String, RoutingStrategy> byName;
    private final RoutingStrategy defaultStrategy;
    /** Groups whose configured strategy is legal but not registered (feature flag off): group -> configured name. */
    private final Map<String, String> degradedGroups;

    /** Pre-validation shape - fixtures that configure no groups. */
    public RoutingStrategyRegistry(List<RoutingStrategy> strategies, String defaultName) {
        this(strategies, defaultName, null);
    }

    /**
     * Throws when {@code name} names nothing. THREE things are legal, and each for its own reason:
     * <ul>
     *   <li>blank or absent - "use the default";</li>
     *   <li>in the closed vocabulary, whether or not its bean is wired - the flag-gated case
     *       ({@code bandit}, {@code lints}), a degradation rather than a mistake;</li>
     *   <li><b>a REGISTERED bean, whether or not it is in the vocabulary</b> - the extension point.
     *       This class's own contract is that "a new rung is added simply by creating a
     *       {@code @Component}", and a hardcoded vocabulary alone would have broken exactly that:
     *       a custom strategy would refuse boot for not being on a list it was never meant to be
     *       on. Caught by the estate, where a test registers a deliberately rogue strategy bean.</li>
     * </ul>
     * A typo matches none of the three, which is what makes the refusal safe.
     */
    private void refuseUnknown(String where, String name) {
        if (name == null || name.isBlank() || RoutingStrategies.isKnown(name)
                || byName.containsKey(RoutingStrategies.canonical(name))) {
            return;
        }
        throw new IllegalStateException("Unknown routing strategy '" + name + "' configured for "
                + where + ". Legal values: " + RoutingStrategies.menu()
                + ", plus any strategy bean registered by this deployment. (A strategy whose "
                + "feature flag is off is still legal and degrades to the default; this name is "
                + "not a strategy at all.)");
    }

    /** A known name whose bean is absent normally degrades; a name that promised a boundary refuses instead. */
    private void refuseSilentDegradation(String where, String name) {
        if (name == null || name.isBlank() || byName.containsKey(RoutingStrategies.canonical(name))
                || !RoutingStrategies.mustNotDegrade(name)) {
            return;
        }
        throw new IllegalStateException("Routing strategy '" + name + "' is configured for " + where
                + " but is not enabled (set pointsman.quality.enabled=true and publish a quality policy). It is "
                + "never replaced by the default strategy: a group promised a quality boundary must not be served "
                + "by weighted-random.");
    }

    @org.springframework.beans.factory.annotation.Autowired
    public RoutingStrategyRegistry(List<RoutingStrategy> strategies,
                                   @Value("${pointsman.routing.default-strategy:weighted-random}") String defaultName,
                                   dev.pointsman.gateway.config.RoutingProperties routing) {
        this.byName = strategies.stream()
                .collect(Collectors.toUnmodifiableMap(RoutingStrategy::name, Function.identity()));

        // REFUSE FIRST, before anything resolves. A typo is a deploy-time mistake in static yaml,
        // and boot is the moment the operator is watching; failing at first use instead would ship
        // the mistake and let traffic discover it.
        refuseUnknown("default-strategy", defaultName);
        if (routing != null && routing.groups() != null) {
            routing.groups().forEach((groupName, group) ->
                    refuseUnknown("group '" + groupName + "'",
                            group == null ? null : group.strategy()));
        }

        refuseSilentDegradation("default-strategy", defaultName);
        if (routing != null && routing.groups() != null) {
            routing.groups().forEach((groupName, group) ->
                    refuseSilentDegradation("group '" + groupName + "'", group == null ? null : group.strategy()));
        }

        RoutingStrategy resolved = byName.get(RoutingStrategies.canonical(defaultName));
        if (resolved == null) {
            // Known but not wired - the flag-gated case for the DEFAULT. Degrade, never refuse.
            resolved = byName.getOrDefault(WeightedRandomStrategy.NAME, strategies.get(0));
            log.warn("Default routing strategy '{}' is legal but not registered (its feature flag "
                            + "is off); using '{}'. Registered: {}",
                    defaultName, resolved.name(), byName.keySet());
        }
        this.defaultStrategy = resolved;
        log.info("RoutingStrategyRegistry loaded {}; default='{}'", byName.keySet(), defaultStrategy.name());
        // STARTUP says what each group will actually do (v1 qualification Q01.03, 24 September 2026): a group naming a
        // legal strategy whose bean is flag-gated off routes with the default, and until now that was said only on
        // its first request. The dashboard reads the same fact from the strategy-availability projection.
        Map<String, String> degraded = new java.util.TreeMap<>();
        if (routing != null && routing.groups() != null) {
            routing.groups().forEach((groupName, group) -> {
                String configured = group == null ? null : group.strategy();
                if (configured != null && !configured.isBlank()
                        && !byName.containsKey(RoutingStrategies.canonical(configured))) {
                    degraded.put(groupName, configured);
                    log.warn("Routing group '{}' names strategy '{}', which is not registered (its feature flag is "
                            + "off); the group routes with the default '{}'", groupName, configured, defaultStrategy.name());
                }
            });
        }
        this.degradedGroups = java.util.Collections.unmodifiableMap(degraded);
    }

    /**
     * The RESOLVED default strategy's name - the one routing actually uses when a group names
     * none. Deliberately not the configured string: a legal-but-unregistered name degrades in
     * the constructor above, and a projection of this value must show what runs, not what was
     * asked for. This bean is {@code @RefreshScope}d, so the read is live.
     */
    /** Groups that name a legal but unregistered strategy and therefore route with the default. */
    public Map<String, String> degradedGroups() {
        return degradedGroups;
    }

    public String defaultStrategyName() {
        return defaultStrategy.name();
    }

    /** The strategy for the given name, or the default for {@code null}/unknown names. */
    public RoutingStrategy get(String name) {
        if (name == null || name.isBlank()) {
            return defaultStrategy;
        }
        RoutingStrategy strategy = byName.get(RoutingStrategies.canonical(name));
        if (strategy == null && RoutingStrategies.mustNotDegrade(name)) {
            // Unreachable for configured groups (construction refused them); reachable only for a name supplied
            // some other way. Refuse rather than degrade, for the same reason.
            throw new IllegalStateException("Routing strategy '" + name + "' is not enabled and never degrades");
        }
        if (strategy == null) {
            // Reachable only for a KNOWN name whose bean is absent (a feature flag is off) -
            // construction refused anything else. Unchanged behaviour for the bandit-off case.
            log.warn("Routing strategy '{}' is not registered (its feature flag is off); using "
                    + "default '{}'", name, defaultStrategy.name());
            return defaultStrategy;
        }
        return strategy;
    }

    public RoutingStrategy getDefault() {
        return defaultStrategy;
    }

    /** The names with a bean behind them right now. A canonical name absent here is legal
     *  config whose feature flag is off ({@code bandit}, {@code lints}, {@code jev}) - the
     *  admin projection reports that distinction so the dashboard can say "switched off"
     *  instead of "not a rule". */
    public java.util.Set<String> registeredNames() {
        return byName.keySet();
    }
}
