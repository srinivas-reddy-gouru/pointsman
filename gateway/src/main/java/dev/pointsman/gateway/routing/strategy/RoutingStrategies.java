package dev.pointsman.gateway.routing.strategy;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * The CLOSED vocabulary of routing-strategy names, and the one source of truth for it.
 *
 * <h2>Why this exists</h2>
 * {@code routing.yml} advertised {@code cost}, {@code latency}, {@code usage} and {@code linucb};
 * the registry held {@code cost-based}, {@code latency-based}, {@code rate-limit-aware} and
 * {@code lints}. Five of ten documented names resolved to nothing, and
 * {@code RoutingStrategyRegistry.get} answered an unknown name with a WARN and the default - so a
 * group configured {@code strategy: cost} silently got weighted-random. Two lists with nothing
 * making them agree is how that happened, so the yaml's documented names are now walked against
 * this set by a test ({@code M-ADVERTISED-STRATEGY-NAMES-RESOLVE}), the way the task-type
 * vocabulary is walked against the 400's menu.
 *
 * <h2>Known is NOT the same as registered, and that distinction is load-bearing</h2>
 * {@code bandit} and {@code lints} are {@code @ConditionalOnProperty("pointsman.bandit.enabled")},
 * so with the flag off their beans do not exist - and {@code routing.yml} ships a live group
 * ({@code test-arena}) configured {@code strategy: bandit}. Treating "no bean" as "typo" would
 * refuse startup for every deployment that has the group configured and the flag unset, which is
 * most of them, and every Spring context in the estate.
 *
 * <p>So this set is deliberately independent of which beans Spring happened to wire:
 * <ul>
 *   <li><b>Unknown name</b> (not in this set) - a typo. Refused at construction of the registry,
 *       which is boot and, since that bean is {@code @RefreshScope}, every config refresh too.</li>
 *   <li><b>Known name, absent bean</b> - a feature flag is off. WARN and fall back to the default,
 *       exactly as before. A degradation, not a mistake.</li>
 * </ul>
 */
public final class RoutingStrategies {

    private RoutingStrategies() { }

    /** The opt-in quality-guarded strategy (feature flag {@code pointsman.quality.enabled}). */
    public static final String QUALITY_GUARDED = "quality-guarded";

    /**
     * Known names that must NEVER degrade to the default when their bean is absent. {@code bandit}, {@code lints}
     * and {@code jev} degrade with a WARN, because they promise nothing a weighted-random pick breaks. A group that
     * names {@code quality-guarded} was promised a quality boundary; serving it with weighted-random would cross
     * that boundary silently, so the registry refuses to start instead (quality-guarded routing, ADR decision 1).
     */
    private static final Set<String> NON_DEGRADABLE = Set.of(QUALITY_GUARDED);

    /** Whether an absent bean for this (known) name must refuse rather than degrade. */
    public static boolean mustNotDegrade(String name) {
        return name != null && NON_DEGRADABLE.contains(canonical(name));
    }

    /**
     * The names the yaml advertises that differ from the bean names. Aliases rather than renames:
     * the bean names appear in logs, decision rows and this project's own docs, and renaming a bean
     * to match a comment would break more than it fixed.
     *
     * <p>{@code linucb} is deliberately NOT here. The implemented sampler is Linear Thompson
     * Sampling, not LinUCB - they are different algorithms, and aliasing the yaml's wrong name onto
     * the right bean would document a falsehood. The yaml is corrected to say {@code lints}.
     */
    private static final Map<String, String> ALIASES = Map.of(
            "latency", LatencyStrategy.NAME,
            "cost",    CostStrategy.NAME,
            "usage",   RateLimitAwareStrategy.NAME);

    /** Every canonical strategy name. Adding a strategy means adding its name here - the same
     *  closed-set contract the task-type hint and the quirk set carry. */
    private static final Set<String> CANONICAL = Set.of(
            PriorityStrategy.NAME,
            WeightedRandomStrategy.NAME,
            RoundRobinStrategy.NAME,
            RandomStrategy.NAME,
            LatencyStrategy.NAME,
            CostStrategy.NAME,
            LeastBusyStrategy.NAME,
            RateLimitAwareStrategy.NAME,
            "bandit",
            "lints",
            "jev",
            QUALITY_GUARDED);

    /** The canonical names alone - what a bean is called, what the dashboard catalog must list
     *  (pinned by {@code StrategyCatalogContractTest}) and what the admin availability projection
     *  reports on. Aliases are yaml spellings and deliberately absent. */
    public static Set<String> canonicalNames() {
        return CANONICAL;
    }

    /** The yaml aliases and the bean name each resolves to - what the dashboard catalog must
     *  mirror (pinned by {@code StrategyCatalogContractTest}), so a group configured
     *  {@code strategy: cost} is explained as cost-based rather than called a typo. */
    public static Map<String, String> aliases() {
        return ALIASES;
    }

    /** Canonical names plus aliases - everything a group may legally be configured with. */
    public static Set<String> known() {
        Set<String> all = new LinkedHashSet<>(CANONICAL);
        all.addAll(ALIASES.keySet());
        return Set.copyOf(all);
    }

    /** The canonical name an alias points at, or {@code name} unchanged when it is not an alias. */
    public static String canonical(String name) {
        return name == null ? null : ALIASES.getOrDefault(name, name);
    }

    /** Whether this name is legal config - regardless of whether its bean is currently wired. */
    public static boolean isKnown(String name) {
        return name != null && (CANONICAL.contains(name) || ALIASES.containsKey(name));
    }

    /** The menu an operator sees in a refusal: canonical names, with each alias shown against the
     *  name it resolves to, so the message doubles as the mapping. */
    public static String menu() {
        java.util.List<String> parts = new java.util.ArrayList<>(CANONICAL.stream().sorted().toList());
        ALIASES.forEach((alias, target) -> parts.add(alias + " (= " + target + ")"));
        return String.join(" | ", parts);
    }
}
