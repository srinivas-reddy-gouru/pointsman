package io.illg.gateway.routing.bandit;

import io.illg.gateway.routing.bandit.ThompsonSampling.Beta;
import io.illg.gateway.routing.strategy.RouteCandidate;
import io.illg.gateway.routing.strategy.RoutingContext;
import io.illg.gateway.routing.strategy.RoutingDecision;
import io.illg.gateway.routing.strategy.RoutingStrategy;
import io.illg.gateway.routing.strategy.WeightedRandomStrategy;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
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
 * <h2>Cold start / stale parameters</h2>
 * A key or arm the learner has not published — including "the learner has never been up" —
 * samples from Beta(1,1), the SAME uniform prior the Python sampler applies to unseen arms.
 * That path bumps {@code gateway.bandit.default_priors.decisions}; the strategy name stays
 * {@code bandit} (it IS Thompson sampling, under flat priors).
 * TODO(WP3 slice 1c): make the default-priors/parameters-absent condition loud and attributed —
 * the counter is the quiet seam 1c amplifies. Behavior deliberately unchanged in 1b.
 *
 * <h2>Fallback</h2>
 * Only an unexpected internal error falls through to {@link WeightedRandomStrategy} (whose
 * decision maps to a null {@code RoutingOutcome.decisionId} → no reward), preserving the 1a seam.
 *
 * <h2>Configuration</h2>
 * <pre>
 * illg.bandit.enabled: true          # registers this strategy + the parameter poll
 * illg.bandit.params-poll-ms: 10000  # background parameter refresh cadence
 * </pre>
 */
@Component
@ConditionalOnProperty(name = "illg.bandit.enabled", havingValue = "true")
public class BanditStrategy implements RoutingStrategy {

    public static final String NAME = "bandit";

    private static final Logger log = LoggerFactory.getLogger(BanditStrategy.class);

    private final BanditParametersRegistry parameters;
    private final WeightedRandomStrategy fallback;
    private final Counter defaultPriorsDecisions;

    public BanditStrategy(BanditParametersRegistry parameters, WeightedRandomStrategy fallback,
                          MeterRegistry meters) {
        this.parameters = parameters;
        this.fallback = fallback;
        this.defaultPriorsDecisions = Counter.builder("gateway.bandit.default_priors.decisions")
                .description("Bandit decisions sampled from uniform Beta(1,1) priors because the "
                        + "learner has not published parameters for the key (cold start or learner down)")
                .register(meters);
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates) {
        try {
            String taskType = TaskTypeClassifier.classify(context.messages());
            String samplingKey = context.tenantId() + ":" + taskType;
            BanditParameters params = parameters.current();
            if (params == null || !params.hasKey(samplingKey)) {
                defaultPriorsDecisions.increment();
            }

            List<String> armIds = candidates.stream().map(RouteCandidate::id).toList();
            ThompsonSampling.Selection selection = ThompsonSampling.select(
                    ThreadLocalRandom.current(), armIds,
                    arm -> params == null ? Beta.UNIFORM : params.betaFor(samplingKey, arm));

            RouteCandidate chosen = candidates.stream()
                    .filter(c -> c.id().equals(selection.armId()))
                    .findFirst()
                    .orElseThrow();   // the sampler only ever selects FROM the candidate list

            String decisionId = UUID.randomUUID().toString();
            log.debug("[bandit] key={} chose={} explore={} paramsVersion={} decisionId={}",
                    samplingKey, chosen.id(), selection.exploration(),
                    params == null ? -1 : params.version(), decisionId);

            return new RoutingDecision(chosen, decisionId, NAME, samplingKey);

        } catch (Exception e) {
            log.warn("[bandit] unexpected error in select — falling back: {}", e.getMessage());
            return fallback.select(context, candidates);
        }
    }
}
