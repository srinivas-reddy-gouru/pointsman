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
 * The {@code decision_id} returned by the policy service is stored in {@link #DECISION_ID}
 * (a per-virtual-thread {@link ThreadLocal}) immediately after selection.  The
 * {@link io.illg.gateway.api.ChatCompletionsController} reads it after the response comes
 * back and passes it to {@link RewardReporter#reportAsync} — satisfying build-plan
 * invariant #6 (decision IDs must correlate rewards).
 *
 * <h2>Fallback</h2>
 * Any failure in the policy service call (timeout, CB open, bad response body) silently
 * falls through to {@link WeightedRandomStrategy}.  In that case {@link #DECISION_ID} is
 * left null, so the controller skips reward reporting — clean, no spurious updates.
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

    /**
     * The {@code decision_id} for the currently-executing virtual thread's bandit selection.
     * Set in {@link #select} and read by the controller after the response is assembled.
     * Cleared by {@link #clearDecisionId()} to avoid stale values on thread reuse.
     */
    static final ThreadLocal<String> DECISION_ID    = new ThreadLocal<>();
    static final ThreadLocal<Long>   CALL_START_MS  = new ThreadLocal<>();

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
                // Policy service unreachable — fall back silently (no ThreadLocal set → no reward).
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

            // Store correlation ids for the controller to pick up after the response.
            DECISION_ID.set(decision.decisionId());
            CALL_START_MS.set(System.currentTimeMillis());

            log.debug("[bandit] tenant={} task={} chose={} explore={} decisionId={}",
                    context.tenantId(), taskType, chosen.id(), decision.exploration(),
                    decision.decisionId());

            return new RoutingDecision(chosen, decision.decisionId(), NAME);

        } catch (Exception e) {
            log.warn("[bandit] unexpected error in select — falling back: {}", e.getMessage());
            return fallback.select(context, candidates);
        }
    }

    // ── Thread-local accessors used by ChatCompletionsController ─────────────

    /** The {@code decision_id} set by the last bandit selection on this virtual thread, or null. */
    public static String currentDecisionId() {
        return DECISION_ID.get();
    }

    /** Wall-clock start time (ms) of the bandit selection, for latency computation. */
    public static Long callStartMs() {
        return CALL_START_MS.get();
    }

    /** Must be called after the controller reads the ThreadLocals to prevent stale values. */
    public static void clearDecisionId() {
        DECISION_ID.remove();
        CALL_START_MS.remove();
    }
}
