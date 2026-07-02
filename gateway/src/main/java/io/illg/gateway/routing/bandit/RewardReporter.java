package io.illg.gateway.routing.bandit;

import io.illg.gateway.api.dto.Usage;
import io.illg.gateway.registry.ModelRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

/**
 * Fires the reward update to the policy service after each provider response.
 *
 * <p>Called from {@link io.illg.gateway.api.ChatCompletionsController} via
 * {@link #reportAsync} — the {@code @Async} annotation ensures it runs off the hot path.
 * Any failure is caught and logged; a reward miss never propagates to the caller.
 *
 * <p>This bean only exists when {@code illg.bandit.enabled=true} — if the bandit is
 * disabled, the controller's {@code Optional<RewardReporter>} is empty and nothing is called.
 */
@Service
@ConditionalOnProperty(name = "illg.bandit.enabled", havingValue = "true")
public class RewardReporter {

    private static final Logger log = LoggerFactory.getLogger(RewardReporter.class);

    private final PolicyClient     policyClient;
    private final RewardComputer   rewardComputer;
    private final CostWindowBuffer costBuffer;
    private final ModelRegistry registry;

    public RewardReporter(PolicyClient policyClient, RewardComputer rewardComputer,
                          CostWindowBuffer costBuffer, ModelRegistry registry) {
        this.policyClient   = policyClient;
        this.rewardComputer = rewardComputer;
        this.costBuffer     = costBuffer;
        this.registry       = registry;
    }

    /**
     * Computes and sends the reward for {@code decisionId}.
     *
     * @param decisionId   the id returned by {@code /policy/decide} (for correlation)
     * @param latencyMs    wall-clock milliseconds from bandit selection to response ready
     * @param model        the concrete model that served the request (for cost lookup)
     * @param usage        token counts; may be null for providers that don't return them
     * @param finishReason the response's {@code finish_reason} field
     */
    @Async
    public void reportAsync(String decisionId, long latencyMs,
                            String model, Usage usage, String finishReason) {
        try {
            int prompt     = usage != null ? usage.promptTokens()     : 0;
            int completion = usage != null ? usage.completionTokens() : 0;
            BigDecimal cost = registry.snapshot().cost(model, prompt, completion);

            // Feed the sliding-window buffer so cost normalisation warms up over time.
            costBuffer.record(cost.doubleValue());

            double reward = rewardComputer.compute(latencyMs, cost.doubleValue(), finishReason);

            policyClient.reward(new PolicyRewardRequest(
                    decisionId, reward, latencyMs, cost.doubleValue(), null));

            log.debug("[bandit] reward sent: decisionId={} reward={:.3f} latency={}ms cost=${:.6f}",
                    decisionId, reward, latencyMs, cost);

        } catch (Exception e) {
            log.debug("[bandit] reward reporting failed (non-fatal): {}", e.getMessage());
        }
    }
}
