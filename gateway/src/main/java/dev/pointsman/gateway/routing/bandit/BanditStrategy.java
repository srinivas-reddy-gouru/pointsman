package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.routing.bandit.ThompsonSampling.Beta;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RoutingContext;
import dev.pointsman.gateway.routing.strategy.RoutingDecision;
import dev.pointsman.gateway.routing.strategy.RoutingStrategy;
import dev.pointsman.gateway.routing.strategy.WeightedRandomStrategy;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Bandit routing with IN-PROCESS Thompson sampling (WP3 1b): the arm is drawn from the
 * locally-held posterior snapshot ({@link BanditParametersRegistry}) — <b>no network call on the
 * hot path</b>. The Python policy service is the background learner: it receives self-describing
 * rewards, updates the posteriors, and republishes; killing it stalls learning, never routing.
 *
 * <h2>Reward correlation</h2>
 * The decision id is GATEWAY-MINTED (there is no remote decide call to issue one). It rides the
 * {@link RoutingDecision} together with the sampling key ({@code "{tenant}:{taskType}"}); the
 * router derives the request's {@code RoutingOutcome} from them, and the reward reports
 * (decisionId, key, arm) SELF-DESCRIBINGLY — attribution to the arm that actually served is
 * structural, with no server-side pending-decision map to go stale (invariant #6, upheld without
 * invariant #7's fragility).
 *
 * <h2>Decision provenance (WP3 1c — loud, attributed fallback)</h2>
 * Every decision is attributed: {@code provenance=posterior} when sampled from published
 * posteriors for the key; {@code provenance=uniform_prior} when flat Beta(1,1) applied (no
 * snapshot, or key unpublished). The attribution rides the decision → outcome → reward wire and
 * tags {@code gateway.bandit.decisions{provenance=…}}, so degraded routing never masquerades as
 * learned routing on any surface. GLOBAL blindness (no snapshot at all — learner never fetched)
 * additionally WARNs once on entering and INFOs once on recovering: state-change-loud, never
 * per-request. A single unpublished KEY with a healthy snapshot is normal cold-start for a new
 * tenant/task — counted and attributed, deliberately not WARNed.
 *
 * <h2>Fallback</h2>
 * Only an unexpected internal error falls through to {@link WeightedRandomStrategy} (whose
 * decision maps to a null {@code RoutingOutcome.decisionId} → no reward), preserving the 1a seam.
 *
 * <h2>Configuration</h2>
 * <pre>
 * pointsman.bandit.enabled: true          # registers this strategy + the parameter poll
 * pointsman.bandit.params-poll-ms: 10000  # background parameter refresh cadence
 * </pre>
 */
@Component
@ConditionalOnProperty(name = "pointsman.bandit.enabled", havingValue = "true")
public class BanditStrategy implements RoutingStrategy {

    public static final String NAME = "bandit";

    private static final Logger log = LoggerFactory.getLogger(BanditStrategy.class);

    /** Decision provenance values — wired through metrics, logs, and the reward payload. */
    public static final String PROVENANCE_POSTERIOR = "posterior";
    public static final String PROVENANCE_UNIFORM_PRIOR = "uniform_prior";
    /** R4: an exploration-floor pick — deliberately uniform-random, propensity exactly 1/n. */
    public static final String PROVENANCE_EXPLORATION_FLOOR = "exploration_floor";
    /** A group with {@code objective: cost}: chosen by the in-process cost sampler (no learner traffic). */
    public static final String PROVENANCE_COST = "cost";

    private final BanditParametersRegistry parameters;
    private final WeightedRandomStrategy fallback;
    private final dev.pointsman.gateway.routing.DecisionLogger decisionLogger;
    private final ExplorationProperties exploration;
    /** REQ-S7-02: the DEPRECATED-arm selection multiplier (0.5 = half the θ), never a reward term. */
    private final double deprecatedPenalty;
    private final Counter posteriorDecisions;
    private final Counter uniformPriorDecisions;
    private final Counter floorDecisions;
    private final Counter costDecisions;
    private final Counter costUnavailable;
    /** Global-blindness latch: no snapshot at all while decisions are being made. WARN once. */
    private final java.util.concurrent.atomic.AtomicBoolean servingBlind =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * Ruling T — the randomness seam, the twin of {@link LinTSStrategy}'s (the identical latent
     * shape was found while building that seam: three ambient {@code ThreadLocalRandom.current()}
     * sites, no injection point). A SUPPLIER, not a held instance — ThreadLocalRandom is
     * per-thread-per-use by contract. The Spring constructor defaults to
     * {@code ThreadLocalRandom::current}: production draws are call-for-call identical to the
     * inline calls this replaces. Seamed for structural consistency + provable production
     * invariance — Thompson's tests never flaked, so its pin proves the seeded draw is
     * deterministic (the seam works), not a reproduction of a break that never happened.
     */
    private final java.util.function.Supplier<java.util.random.RandomGenerator> rng;

    @org.springframework.beans.factory.annotation.Autowired
    public BanditStrategy(BanditParametersRegistry parameters, WeightedRandomStrategy fallback,
                          MeterRegistry meters, dev.pointsman.gateway.routing.DecisionLogger decisionLogger,
                          ExplorationProperties exploration,
                          @org.springframework.beans.factory.annotation.Value(
                                  "${pointsman.routing.deprecated-weight-penalty:0.5}") double deprecatedPenalty) {
        this(parameters, fallback, meters, decisionLogger, exploration, deprecatedPenalty,
                ThreadLocalRandom::current);
    }

    public BanditStrategy(BanditParametersRegistry parameters, WeightedRandomStrategy fallback,
                          MeterRegistry meters, dev.pointsman.gateway.routing.DecisionLogger decisionLogger,
                          ExplorationProperties exploration, double deprecatedPenalty,
                          java.util.function.Supplier<java.util.random.RandomGenerator> rng) {
        this.rng = rng;
        this.parameters = parameters;
        this.fallback = fallback;
        this.decisionLogger = decisionLogger;
        this.exploration = exploration;
        this.deprecatedPenalty = deprecatedPenalty;
        this.posteriorDecisions = Counter.builder("gateway.bandit.decisions")
                .tag("provenance", PROVENANCE_POSTERIOR)
                .description("Bandit decisions sampled from published posteriors")
                .register(meters);
        this.uniformPriorDecisions = Counter.builder("gateway.bandit.decisions")
                .tag("provenance", PROVENANCE_UNIFORM_PRIOR)
                .description("Bandit decisions sampled from uniform Beta(1,1) priors — cold start "
                        + "or blind learner; alert when this dominates")
                .register(meters);
        this.floorDecisions = Counter.builder("gateway.bandit.decisions")
                .tag("provenance", PROVENANCE_EXPLORATION_FLOOR)
                .description("R4 exploration-floor picks (uniform-random backstop) — this rate IS "
                        + "the floor-activation monitoring signal")
                .register(meters);
        this.costDecisions = Counter.builder("gateway.bandit.decisions")
                .tag("provenance", PROVENANCE_COST)
                .description("objective: cost decisions (in-process cost sampler, no learner traffic)")
                .register(meters);
        this.costUnavailable = Counter.builder("gateway.bandit.cost_objective_unavailable")
                .description("objective: cost requests decided by the balanced bandit because the cost sampler "
                        + "or the registry was not available")
                .register(meters);
    }

    @Override
    public String name() {
        return NAME;
    }

    /**
     * The group objectives (16 Oct 2026). {@code balanced} (the default, and the only behaviour before this) is the
     * Thompson sampler below on the learner's blended reward. {@code cost} hands the group's already-filtered members
     * to the in-process cost sampler: lowest sampled cost per completed call, started from declared prices, no
     * learner traffic. Absent wiring (no routing properties or no sampler) = balanced, counted.
     */
    private volatile org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.config.RoutingProperties> routing;
    private volatile dev.pointsman.gateway.quality.routing.QualityCostSelector costSampler;
    private volatile org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.registry.ModelRegistry> registry;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setObjectiveWiring(
            org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.config.RoutingProperties> routing,
            org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.quality.routing.QualityCostSelector> costSampler,
            org.springframework.beans.factory.ObjectProvider<dev.pointsman.gateway.registry.ModelRegistry> registry) {
        this.routing = routing;
        this.costSampler = costSampler.getIfAvailable();
        this.registry = registry;
    }

    /** For tests: the sampler and a fixed objective lookup. */
    public void setCostObjective(dev.pointsman.gateway.quality.routing.QualityCostSelector costSampler,
                                 java.util.function.Function<String, String> objectiveOfGroup,
                                 java.util.function.Supplier<dev.pointsman.gateway.registry.RegistrySnapshot> registry) {
        this.costSampler = costSampler;
        this.objectiveOverride = objectiveOfGroup;
        this.registryOverride = registry;
    }

    private volatile java.util.function.Function<String, String> objectiveOverride;
    private volatile java.util.function.Supplier<dev.pointsman.gateway.registry.RegistrySnapshot> registryOverride;

    /** The objective of the request's group: {@code balanced} unless the group declares {@code cost}. */
    String objectiveOf(RoutingContext context) {
        String group = context == null ? null : context.groupName();
        if (group == null) {
            return dev.pointsman.gateway.config.RoutingProperties.ModelGroup.OBJECTIVE_BALANCED;
        }
        var override = objectiveOverride;
        if (override != null) {
            String o = override.apply(group);
            return o == null ? dev.pointsman.gateway.config.RoutingProperties.ModelGroup.OBJECTIVE_BALANCED : o;
        }
        var props = routing == null ? null : routing.getIfAvailable();
        var g = props == null || props.groups() == null ? null : props.groups().get(group);
        return g == null ? dev.pointsman.gateway.config.RoutingProperties.ModelGroup.OBJECTIVE_BALANCED
                : g.objectiveOrDefault();
    }

    private dev.pointsman.gateway.registry.RegistrySnapshot registryOf(RoutingContext context) {
        if (context.pinnedRegistry() != null) {
            return context.pinnedRegistry();
        }
        var override = registryOverride;
        if (override != null) {
            return override.get();
        }
        var r = registry == null ? null : registry.getIfAvailable();
        return r == null ? null : r.snapshot();
    }

    /** {@code objective: cost}; null = not applicable here (no sampler or registry), the balanced path decides. */
    private RoutingDecision costDecision(RoutingContext context, List<RouteCandidate> candidates) {
        var sampler = costSampler;
        var reg = registryOf(context);
        if (sampler == null || reg == null || candidates.isEmpty()) {
            costUnavailable.increment();
            return null;
        }
        int tokens = TaskTypeClassifier.estimateTokens(context.messages());
        String taskType = context.taskType() != null ? context.taskType() : TaskTypeClassifier.classify(context.messages());
        String scope = CostObjectiveScope.scopeOf(context.tenantId(), context.groupName());
        RouteCandidate chosen = sampler.chooseIn(scope, candidates, reg, tokens);
        costDecisions.increment();
        return new RoutingDecision(chosen, UUID.randomUUID().toString(), NAME, null, PROVENANCE_COST,
                dev.pointsman.gateway.routing.strategy.DecisionContext.of(taskType, tokens),
                new CostObjectiveScope(scope, candidates.stream().map(RouteCandidate::model).distinct().toList(),
                        context.tenantId()));
    }

    @Override
    public RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates) {
        if (dev.pointsman.gateway.config.RoutingProperties.ModelGroup.OBJECTIVE_COST.equals(objectiveOf(context))) {
            RoutingDecision d = costDecision(context, candidates);
            if (d != null) {
                return d;
            }
        }
        try {
            // The caller's validated X-Task-Type hint outranks the regex classifier: the caller
            // knows what workload this is, the regexes only guess - and the guess collapsed a
            // whole bake-off into one ":chat" posterior. Null hint = today's behavior exactly.
            String taskType = context.taskType() != null
                    ? context.taskType()
                    : TaskTypeClassifier.classify(context.messages());
            // The key comes from the registry (see BanditParametersRegistry.samplingKey): it must
            // name the same key the learner publishes, composition tag and all, or this sampler
            // reads a cold-start prior forever without a single error.
            String samplingKey = parameters.samplingKey(context.tenantId(), taskType);
            BanditParameters params = parameters.current();

            // Provenance: a decision is "posterior" only when the learner has published this key.
            // (A known key with a new arm still counts as posterior — exploring a fresh arm inside
            // a learned key is normal Thompson behavior, not degraded routing.)
            boolean posterior = params != null && params.hasKey(samplingKey);
            String provenance = posterior ? PROVENANCE_POSTERIOR : PROVENANCE_UNIFORM_PRIOR;
            (posterior ? posteriorDecisions : uniformPriorDecisions).increment();

            // State-change-loud, never per-request: entering GLOBAL blindness (no snapshot at all)
            // WARNs once; the first posterior-capable decision after recovery INFOs once. A single
            // unpublished key under a healthy snapshot is expected cold-start — counted, not warned.
            if (params == null) {
                if (servingBlind.compareAndSet(false, true)) {
                    log.warn("[bandit] decisions are now UNIFORM-RANDOM: no parameters have ever "
                            + "been fetched (learner down or cold). Serving continues; learned "
                            + "routing is OFF until parameters arrive. First blind key: {}", samplingKey);
                }
            } else if (servingBlind.compareAndSet(true, false)) {
                log.info("[bandit] recovered from blind serving: parameters version {} now held — "
                        + "sampling from published posteriors again", params.version());
            }

            // R4 exploration floor: with probability ε, a UNIFORM-RANDOM pick instead of the
            // Thompson draw — the backstop guaranteeing no arm is ever permanently abandoned.
            // A coin flip AROUND the sampler (never inside it: the parity-tested math is
            // untouched); distinct provenance, propensity exactly 1/n in the decision log.
            RouteCandidate chosen;
            String tenant = context.tenantId();
            // F03/F08: the decision-time context and the policy in force, captured ONCE here and
            // carried into the decision record and every reward event of this decision.
            dev.pointsman.gateway.routing.strategy.DecisionContext decisionContext =
                    dev.pointsman.gateway.routing.strategy.DecisionContext.of(taskType,
                            TaskTypeClassifier.estimateTokens(context.messages()));
            java.util.function.Function<String, Double> selectionWeight =
                    DeprecationPenalty.selectionWeight(candidates, deprecatedPenalty);
            Map<String, Double> weights = new java.util.LinkedHashMap<>();
            for (RouteCandidate c : candidates) {
                weights.put(c.id(), selectionWeight.apply(c.id()));
            }
            Double floor = exploration == null ? null : exploration.floorFor(tenant);
            if (floor != null && rng.get().nextDouble() < floor) {
                chosen = candidates.get(rng.get().nextInt(candidates.size()));
                floorDecisions.increment();
                String decisionId = UUID.randomUUID().toString();
                if (decisionLogger != null) {
                    decisionLogger.logBandit(decisionId, samplingKey, candidates, chosen,
                            PROVENANCE_EXPLORATION_FLOOR, params, weights, floor, decisionContext);
                }
                log.debug("[bandit] key={} chose={} provenance={} decisionId={}",
                        samplingKey, chosen.id(), PROVENANCE_EXPLORATION_FLOOR, decisionId);
                return new RoutingDecision(chosen, decisionId, NAME, samplingKey,
                        PROVENANCE_EXPLORATION_FLOOR, decisionContext);
            }

            List<String> armIds = candidates.stream().map(RouteCandidate::id).toList();
            // REQ-S7-02: DEPRECATED arms carry a selection weight (< 1) applied AROUND the parity-tested
            // draw — deprioritized, never excluded, and the posterior is never touched (REQ-S7-01).
            ThompsonSampling.Selection selection = ThompsonSampling.select(
                    rng.get(), armIds,
                    arm -> params == null ? Beta.UNIFORM : params.betaFor(samplingKey, arm),
                    selectionWeight);

            chosen = candidates.stream()
                    .filter(c -> c.id().equals(selection.armId()))
                    .findFirst()
                    .orElseThrow();   // the sampler only ever selects FROM the candidate list

            String decisionId = UUID.randomUUID().toString();
            // R2 propensity log: pass the EXACT snapshot this decision sampled from (race-free —
            // never a re-read that a background poll could have swapped in between).
            if (decisionLogger != null) {
                decisionLogger.logBandit(decisionId, samplingKey, candidates, chosen, provenance, params,
                        weights, floor, decisionContext);
            }
            log.debug("[bandit] key={} chose={} explore={} provenance={} paramsVersion={} decisionId={}",
                    samplingKey, chosen.id(), selection.exploration(), provenance,
                    params == null ? -1 : params.version(), decisionId);

            return new RoutingDecision(chosen, decisionId, NAME, samplingKey, provenance, decisionContext);

        } catch (Exception e) {
            log.warn("[bandit] unexpected error in select — falling back: {}", e.getMessage());
            return fallback.select(context, candidates);
        }
    }
}
