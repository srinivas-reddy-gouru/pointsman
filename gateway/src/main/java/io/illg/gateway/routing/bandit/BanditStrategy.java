package io.illg.gateway.routing.bandit;

import io.illg.gateway.routing.strategy.RouteCandidate;
import io.illg.gateway.routing.strategy.RoutingContext;
import io.illg.gateway.routing.strategy.RoutingDecision;
import io.illg.gateway.routing.strategy.RoutingStrategy;
import io.illg.gateway.routing.strategy.WeightedRandomStrategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Bandit-based routing strategy that delegates arm selection to the Python policy service
 * (Thompson Sampling in Week 8, LinUCB in Week 9).
 *
 * <h2>Reward correlation</h2>
 * The {@code decision_id} returned by the policy service rides the {@link RoutingDecision} this
 * strategy returns; {@code ModelRouter} derives a {@code RoutingOutcome} from it at decision time
 * and records it into the request's {@code RoutingOutcome.Capture}, which the
 * {@link io.illg.gateway.api.ChatCompletionsController} holds for the request's lifetime and reads
 * when it calls {@link RewardReporter#reportAsync} — satisfying build-plan invariant #6 (decision
 * IDs must correlate rewards). The correlation is an explicit object threaded through the call
 * chain: no per-thread state, nothing to clear, nothing to leak across requests.
 *
 * <h2>Fallback</h2>
 * Any failure in the policy service call (timeout, CB open, bad response body) silently falls
 * through to {@link WeightedRandomStrategy}. The fallback's decision carries the fallback's own
 * strategy name, so its locally-generated id maps to a null {@code RoutingOutcome.decisionId()}
 * and the controller skips reward reporting — clean, no spurious updates.
 *
 * <h2>Configuration</h2>
 * <pre>
 * illg.bandit.enabled: true   # must be set to register this strategy bean
 * </pre>
 */
@Component
@ConditionalOnProperty(name = "illg.bandit.enabled", havingValue = "true")
public class BanditStrategy implements RoutingStrategy {

    public static final String NAME = "bandit";

    private static final Logger log = LoggerFactory.getLogger(BanditStrategy.class);

    private final PolicyClient           policyClient;
    private final WeightedRandomStrategy fallback;

    public BanditStrategy(PolicyClient policyClient, WeightedRandomStrategy fallback) {
        this.policyClient = policyClient;
        this.fallback     = fallback;
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public RoutingDecision select(RoutingContext context, List<RouteCandidate> candidates) {
        try {
            List<String> candidateIds = candidates.stream().map(RouteCandidate::id).toList();
            String taskType = TaskTypeClassifier.classify(context.messages());

            int tokens = TaskTypeClassifier.estimateTokens(context.messages());
            Map<String, Double> featureMap = Map.of(
                    "log_prompt_length", Math.log(tokens),
                    "is_code",      "code".equals(taskType)      ? 1.0 : 0.0,
                    "is_summarize", "summarize".equals(taskType) ? 1.0 : 0.0,
                    "is_extract",   "extract".equals(taskType)   ? 1.0 : 0.0,
                    "is_chat",      "chat".equals(taskType)      ? 1.0 : 0.0
            );

            PolicyDecideRequest req = new PolicyDecideRequest(
                    context.tenantId(), taskType, candidateIds, featureMap);

            Optional<PolicyDecideResponse> resp = policyClient.decide(req);
            if (resp.isEmpty()) {
                // Policy service unreachable — fall back silently (the fallback's decision maps to a
                // null RoutingOutcome.decisionId → no reward reported).
                // TODO(WP3 slice 1c): make this fallback LOUD and attributed (metric + outcome
                // strategy field consumed downstream). Behavior deliberately unchanged in 1a.
                return fallback.select(context, candidates);
            }

            PolicyDecideResponse decision = resp.get();
            String chosenId = decision.choice();

            RouteCandidate chosen = candidates.stream()
                    .filter(c -> c.id().equals(chosenId))
                    .findFirst()
                    .orElseGet(() -> {
                        log.warn("[bandit] policy choice '{}' not in candidate list {}; using fallback",
                                chosenId, candidateIds);
                        return fallback.select(context, candidates).candidate();
                    });

            log.debug("[bandit] tenant={} task={} chose={} explore={} decisionId={}",
                    context.tenantId(), taskType, chosen.id(), decision.exploration(),
                    decision.decisionId());

            return new RoutingDecision(chosen, decision.decisionId(), NAME);

        } catch (Exception e) {
            log.warn("[bandit] unexpected error in select — falling back: {}", e.getMessage());
            return fallback.select(context, candidates);
        }
    }
}
