package dev.pointsman.gateway.routing.bandit;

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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Linear Thompson Sampling as a configurable strategy (R5 Deliverable 1) — OPT-IN via
 * {@code strategy: lints} on a group; no existing group is affected. Contextual (the d=5
 * feature vector) and stochastic (samples θ̃ ~ N(θ̂, v²A⁻¹) gateway-side from the published
 * θ̂/chol state — the 1b SPOF-removal preserved: no per-request learner call, parity-gated by
 * {@code LinTSSamplingParityTest}).
 *
 * <p>Provenance follows the 1c vocabulary: {@code posterior} when the key has published LinTS
 * state, {@code uniform_prior} when sampling the cold-start prior (θ̂=0, L=I — the learner's own
 * prior, one math). Decision-time θ̂/chol snapshots log to the decision_log (propensity NULL,
 * offline-reconstructable — the R2 pattern). Rewards flow self-describingly like every bandit
 * decision, carrying the DECISION-TIME ln(estimated prompt tokens) the arm was sampled with
 * (F03, September 2026 review) so the learner updates LinTS state on the x that decided; the
 * provider's count is an outcome measure and no longer replaces it. The decision record in
 * the log carries the exact vector, its schema and the penalty's multipliers (F08).
 */
@Component
@ConditionalOnProperty(name = "pointsman.bandit.enabled", havingValue = "true")
public class LinTSStrategy implements RoutingStrategy {

    public static final String NAME = "lints";

    private static final Logger log = LoggerFactory.getLogger(LinTSStrategy.class);

    private final BanditParametersRegistry parameters;
    private final WeightedRandomStrategy fallback;
    private final dev.pointsman.gateway.routing.DecisionLogger decisionLogger;
    private final double v;
    /** REQ-S7-02: the DEPRECATED-arm selection penalty (shared config with the Thompson bandit). */
    private final double deprecatedPenalty;
    private final Counter posteriorDecisions;
    private final Counter uniformPriorDecisions;
    /**
     * Ruling T — the randomness seam, completing the pattern the math layer already documents
     * ({@link LinTSSampling#select} takes a {@link java.util.random.RandomGenerator}; "production
     * passes ThreadLocalRandom.current()"). A SUPPLIER, not a held instance: ThreadLocalRandom is
     * per-thread-per-use by contract — holding one instance would silently break the production
     * path's thread-safety while every test stayed green. The Spring constructor defaults to
     * {@code ThreadLocalRandom::current}, so the production draw is call-for-call identical to the
     * inline call it replaces; tests inject a seeded generator and become deterministic.
     */
    private final java.util.function.Supplier<java.util.random.RandomGenerator> rng;

    @org.springframework.beans.factory.annotation.Autowired
    public LinTSStrategy(BanditParametersRegistry parameters, WeightedRandomStrategy fallback,
                         MeterRegistry meters, dev.pointsman.gateway.routing.DecisionLogger decisionLogger,
                         @Value("${pointsman.bandit.lints.v:0.5}") double v,
                         @Value("${pointsman.routing.deprecated-weight-penalty:0.5}") double deprecatedPenalty) {
        this(parameters, fallback, meters, decisionLogger, v, deprecatedPenalty,
                ThreadLocalRandom::current);
    }

    public LinTSStrategy(BanditParametersRegistry parameters, WeightedRandomStrategy fallback,
                         MeterRegistry meters, dev.pointsman.gateway.routing.DecisionLogger decisionLogger,
                         double v, double deprecatedPenalty,
                         java.util.function.Supplier<java.util.random.RandomGenerator> rng) {
        this.rng = rng;
        this.parameters = parameters;
        this.fallback = fallback;
        this.decisionLogger = decisionLogger;
        this.v = v;
        this.deprecatedPenalty = deprecatedPenalty;
        this.posteriorDecisions = Counter.builder("gateway.lints.decisions")
                .tag("provenance", BanditStrategy.PROVENANCE_POSTERIOR)
                .description("LinTS decisions sampled from published state").register(meters);
        this.uniformPriorDecisions = Counter.builder("gateway.lints.decisions")
                .tag("provenance", BanditStrategy.PROVENANCE_UNIFORM_PRIOR)
                .description("LinTS decisions sampled from the cold-start prior").register(meters);
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates) {
        try {
            // Hint-over-classifier, identical to BanditStrategy: the two samplers must key the
            // same request the same way or the posteriors fragment across strategies.
            String taskType = context.taskType() != null
                    ? context.taskType()
                    : TaskTypeClassifier.classify(context.messages());
            // Same seam as BanditStrategy - the two samplers must key the same request the same
            // way, composition tag included, or the posteriors fragment across strategies.
            String samplingKey = parameters.samplingKey(context.tenantId(), taskType);
            BanditParameters params = parameters.current();
            Map<String, LinTSSampling.Arm> published =
                    params == null ? Map.of() : params.lintsFor(samplingKey);

            boolean posterior = !published.isEmpty();
            String provenance = posterior
                    ? BanditStrategy.PROVENANCE_POSTERIOR
                    : BanditStrategy.PROVENANCE_UNIFORM_PRIOR;
            (posterior ? posteriorDecisions : uniformPriorDecisions).increment();

            // The decision-time context: the gateway's token ESTIMATE (§R5 documented delta).
            int tokens = TaskTypeClassifier.estimateTokens(context.messages());
            // F03/F08: captured once, carried into the decision record and every reward event
            dev.pointsman.gateway.routing.strategy.DecisionContext decisionContext =
                    dev.pointsman.gateway.routing.strategy.DecisionContext.of(taskType, tokens);
            double[] x = decisionContext.x();

            List<String> armIds = candidates.stream().map(RouteCandidate::id).toList();
            // REQ-S7-02: DEPRECATED arms carry a selection penalty (additive in log-space for the
            // unbounded LinTS score) applied AROUND the parity-tested draw — the state is never touched.
            java.util.function.Function<String, Double> selectionWeight =
                    DeprecationPenalty.selectionWeight(candidates, deprecatedPenalty);
            Map<String, Double> weights = new LinkedHashMap<>();
            for (RouteCandidate c : candidates) {
                weights.put(c.id(), selectionWeight.apply(c.id()));
            }
            String chosenId = LinTSSampling.select(rng.get(), armIds, published, x, v, selectionWeight);
            RouteCandidate chosen = candidates.stream()
                    .filter(c -> c.id().equals(chosenId))
                    .findFirst()
                    .orElseThrow();

            String decisionId = UUID.randomUUID().toString();
            if (decisionLogger != null) {
                Map<String, Object> snapshot = new LinkedHashMap<>();
                snapshot.put("sampler", NAME);
                snapshot.put("v", v);
                for (RouteCandidate c : candidates) {
                    LinTSSampling.Arm arm = published.get(c.id());
                    snapshot.put(c.id(), arm == null ? "prior"
                            : Map.of("theta", arm.theta(), "chol", arm.chol()));
                }
                decisionLogger.logLints(decisionId, samplingKey, candidates, chosen, provenance,
                        snapshot, params == null ? null : params.version(), weights, decisionContext);
            }
            log.debug("[lints] key={} chose={} provenance={} decisionId={}",
                    samplingKey, chosen.id(), provenance, decisionId);
            return new RoutingDecision(chosen, decisionId, NAME, samplingKey, provenance, decisionContext);

        } catch (Exception e) {
            log.warn("[lints] unexpected error in select — falling back: {}", e.getMessage());
            return fallback.select(context, candidates);
        }
    }
}
