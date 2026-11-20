package dev.pointsman.gateway.config;

import dev.pointsman.gateway.routing.RoutingMode;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.util.List;
import java.util.Map;

/**
 * YAML-driven routing rules that map model-name patterns to provider names.
 *
 * <pre>
 * pointsman:
 *   routing:
 *     default-provider: openai
 *     rules:
 *       - provider: openai
 *         patterns: ["^gpt-.*", "^o[13]-.*", "^chatgpt-.*"]
 *       - provider: anthropic
 *         patterns: ["^claude-.*"]
 *       - provider: ollama
 *         patterns: ["^llama.*", "^mistral.*", "^phi.*"]
 * </pre>
 *
 * <h2>Why external config instead of hardcoded {@code supports()} checks?</h2>
 * <p>Routing is a <em>policy decision</em>; provider capability is a
 * <em>technical declaration</em>. Keeping them separate means:
 * <ul>
 *   <li>A new model prefix (e.g. {@code deepseek-r2}) needs one YAML line, no Java edit.</li>
 *   <li>Routing is snapshot-driven: a concrete model's provider comes from its registry
 *       row (the P2 admin surface), and the bandit/strategy ladder selects among a group's
 *       deployments — provider capability declarations ({@code supports()}) stay orthogonal.</li>
 *   <li>Different deployments (staging vs. prod) can use different routing rules
 *       without recompiling.</li>
 * </ul>
 *
 * <p>{@link dev.pointsman.gateway.routing.LlmProvider#supports} still exists as a
 * <em>capability</em> declaration — it is used only for model substitution during
 * fallback, not for primary routing decisions.
 */
@ConfigurationProperties(prefix = "pointsman.routing")
public record RoutingProperties(
        List<RoutingRule> rules,
        String defaultProvider,
        Map<String, ModelGroup> groups,
        // Smart routing — tier names for each RoutingMode (blank-model path)
        String defaultTier,
        String balancedTier,
        String qualityTier,
        boolean smartRoutingEnabled,
        // Per-provider outbound rate-limit thresholds for ProviderHealthRegistry
        Map<String, ProviderRateLimit> providerLimits
) {

    /**
     * A single routing rule: a provider name plus one or more regex patterns.
     * The first rule whose pattern matches the requested model name wins.
     */
    public record RoutingRule(
            String provider,
            List<String> patterns
    ) {}

    /**
     * A <b>model group</b>: a logical model name that resolves to several candidate deployments, which
     * the configured {@code strategy} (from the routing strategy ladder) chooses between per request.
     *
     * <pre>
     * pointsman:
     *   routing:
     *     groups:
     *       chat-smart:
     *         strategy: weighted-random
     *         when: "#headers['X-Priority'] == 'high'"
     *         description: "Fast multi-provider chat for low-latency use cases"
     *         candidates:
     *           - { provider: openai,    model: gpt-4o-mini,       weight: 7 }
     *           - { provider: anthropic, model: claude-haiku-4-5,  weight: 3 }
     * </pre>
     *
     * A request whose model name is <em>not</em> a configured group keeps the existing
     * provider-by-rules routing untouched.
     *
     * <p>{@code when} is a SpEL expression evaluated per-request — see
     * {@link dev.pointsman.gateway.routing.WhenExpressionEvaluator}. If it evaluates to {@code false},
     * the group is skipped and the request falls through to provider-by-rules routing.
     *
     * <p>{@code description} is used by semantic routing: an embedding of this text is compared to
     * the embedding of the user's prompt to select the best group for blank-model requests.
     */
    public record ModelGroup(
            String strategy,
            List<Candidate> candidates,
            String downgradeTo,
            String when,
            String description,
            /* R5: bandit-as-advisor — a weighted-random group opts into policy-derived weights
             * (posterior means) with a confidence gate and fail-static degradation to the
             * operator's static weights. Off (null/false) = exactly pre-R5 behavior. */
            Boolean learnedWeights,
            /* Session affinity: keep a conversation on the provider it is already talking to, so
             * the PROVIDER's prompt cache can hit. A WRAPPER around the strategy above, never a
             * replacement for it - affinity answers "does this conversation already have a
             * provider", the strategy answers "which one is best" - so it composes with every rung.
             * Off (null/false) = exactly pre-affinity behaviour, byte for byte. */
            Boolean sessionAffinity,
            /* What a strategy: bandit group optimises (16 Oct 2026). Absent or "balanced" = the bandit as it has
             * always been: Thompson sampling on the learner's blended reward (success, latency, length, relative
             * cost, optional ratings). "cost" = Thompson sampling on each member's OBSERVED cost per completed call,
             * started from declared prices, in-process, no learner traffic (QualityCostSelector). A closed
             * vocabulary: an unknown value, or an objective on a group whose strategy is not bandit, refuses startup. */
            String objective
    ) {
        public static final String OBJECTIVE_BALANCED = "balanced";
        public static final String OBJECTIVE_COST = "cost";
        public static final java.util.Set<String> OBJECTIVES = java.util.Set.of(OBJECTIVE_BALANCED, OBJECTIVE_COST);

        /** Marks the canonical constructor for binding, since the convenience constructors below add more. */
        @ConstructorBinding
        public ModelGroup {
            if (objective != null) {
                if (!OBJECTIVES.contains(objective)) {
                    throw new IllegalArgumentException("routing group objective '" + objective
                            + "' is not one of " + new java.util.TreeSet<>(OBJECTIVES));
                }
                if (!"bandit".equals(strategy)) {
                    throw new IllegalArgumentException("a routing group objective applies only to strategy: bandit"
                            + " (this group's strategy is " + strategy + ")");
                }
            }
        }

        /** Pre-objective seven-arg shape: the bandit's balanced objective. */
        public ModelGroup(String strategy, List<Candidate> candidates, String downgradeTo, String when,
                          String description, Boolean learnedWeights, Boolean sessionAffinity) {
            this(strategy, candidates, downgradeTo, when, description, learnedWeights, sessionAffinity, null);
        }

        /** The objective in force: {@code balanced} unless the group says {@code cost}. */
        public String objectiveOrDefault() {
            return objective == null ? OBJECTIVE_BALANCED : objective;
        }

        public ModelGroup(String strategy, List<Candidate> candidates, String downgradeTo,
                          String when, String description) {
            this(strategy, candidates, downgradeTo, when, description, null, null);
        }

        /** Pre-affinity six-arg shape (R5 call sites): learned weights, no affinity. */
        public ModelGroup(String strategy, List<Candidate> candidates, String downgradeTo,
                          String when, String description, Boolean learnedWeights) {
            this(strategy, candidates, downgradeTo, when, description, learnedWeights, null);
        }

        /** Convenience for tests / simple groups with no tier-downgrade chain or conditional/semantic fields. */
        public ModelGroup(String strategy, List<Candidate> candidates) {
            this(strategy, candidates, null, null, null, null, null);
        }

        /** Convenience for tests / configs with a downgrade-to chain but no when/description. */
        public ModelGroup(String strategy, List<Candidate> candidates, String downgradeTo) {
            this(strategy, candidates, downgradeTo, null, null, null, null);
        }

        public boolean learnedWeightsEnabled() {
            return Boolean.TRUE.equals(learnedWeights);
        }

        public boolean sessionAffinityEnabled() {
            return Boolean.TRUE.equals(sessionAffinity);
        }
    }

    /**
     * Per-provider outbound rate-limit thresholds used by {@link dev.pointsman.gateway.routing.ProviderHealthRegistry}.
     * A provider is considered at capacity when its rolling 60-second usage exceeds 90% of these limits.
     *
     * <pre>
     * pointsman:
     *   routing:
     *     provider-limits:
     *       openai:     { tpm: 150000, rpm: 3000 }
     *       anthropic:  { tpm: 100000, rpm: 2000 }
     * </pre>
     *
     * Missing or zero values mean no limit is tracked for that dimension.
     */
    public record ProviderRateLimit(long tpm, long rpm) {}

    /** One deployment in a {@link ModelGroup}: a provider, the concrete model, and a routing weight. */
    public record Candidate(
            String provider,
            String model,
            Integer weight
    ) {}

    /**
     * Apply defaults when values are absent from YAML. Annotated {@code @ConstructorBinding} so Spring
     * uses this canonical constructor for {@code @ConfigurationProperties} binding despite the
     * convenience constructor below (otherwise the two constructors make binding ambiguous).
     */
    @ConstructorBinding
    public RoutingProperties {
        if (defaultProvider == null || defaultProvider.isBlank()) defaultProvider = "openai";
        if (rules == null) rules = List.of();
        if (groups == null) groups = Map.of();
        if (providerLimits == null) providerLimits = Map.of();
    }

    /**
     * The tier group name to route to for the given {@link RoutingMode}, with graceful cascading
     * fallback: QUALITY → BALANCED → COST. Returns {@code null} if no tier is configured at all.
     */
    public String tierFor(RoutingMode mode) {
        return switch (mode) {
            case QUALITY  -> firstNonBlank(qualityTier, balancedTier, defaultTier);
            case BALANCED -> firstNonBlank(balancedTier, defaultTier);
            case COST     -> blankToNull(defaultTier);
        };
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            String t = blankToNull(v);
            if (t != null) return t;
        }
        return null;
    }

    private static String blankToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    /** Convenience for tests/simple configs without model groups or smart routing. */
    public RoutingProperties(List<RoutingRule> rules, String defaultProvider) {
        this(rules, defaultProvider, Map.of(), null, null, null, false, Map.of());
    }

    /** Convenience for tests/simple configs with groups but without smart routing. */
    public RoutingProperties(List<RoutingRule> rules, String defaultProvider, Map<String, ModelGroup> groups) {
        this(rules, defaultProvider, groups, null, null, null, false, Map.of());
    }
}
