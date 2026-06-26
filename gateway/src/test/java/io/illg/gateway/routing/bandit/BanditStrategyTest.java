package io.illg.gateway.routing.bandit;

import io.illg.gateway.api.dto.ChatMessage;
import io.illg.gateway.routing.strategy.RouteCandidate;
import io.illg.gateway.routing.strategy.RoutingContext;
import io.illg.gateway.routing.strategy.RoutingDecision;
import io.illg.gateway.routing.strategy.WeightedRandomStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BanditStrategyTest {

    private static final RouteCandidate A = RouteCandidate.of("openai", "gpt-4o-mini");
    private static final RouteCandidate B = RouteCandidate.of("anthropic", "claude-haiku-4-5");

    private final PolicyClient          policyClient = mock(PolicyClient.class);
    private final WeightedRandomStrategy fallback    = new WeightedRandomStrategy();
    private final BanditStrategy         strategy    = new BanditStrategy(policyClient, fallback);

    private static final RoutingContext CTX = RoutingContext.of("chat-smart", "tenant-1",
            List.of(new ChatMessage("user", "Hello, how are you?")));

    @BeforeEach
    void clearThreadLocal() {
        BanditStrategy.clearDecisionId();
    }

    // ── Happy path ────────────────────────────────────────────────────────────

    @Test
    void selectsTheCandidateChosenByPolicyService() {
        PolicyDecideResponse response = new PolicyDecideResponse(
                "decision-abc", A.id(), java.util.Map.of(A.id(), 0.7, B.id(), 0.3), false);
        when(policyClient.decide(any())).thenReturn(Optional.of(response));

        RoutingDecision decision = strategy.select(CTX, List.of(A, B));

        assertThat(decision.candidate()).isEqualTo(A);
        assertThat(decision.strategy()).isEqualTo(BanditStrategy.NAME);
        assertThat(decision.decisionId()).isEqualTo("decision-abc");
    }

    @Test
    void storesDecisionIdInThreadLocal() {
        PolicyDecideResponse response = new PolicyDecideResponse(
                "decision-xyz", B.id(), java.util.Map.of(A.id(), 0.4, B.id(), 0.6), true);
        when(policyClient.decide(any())).thenReturn(Optional.of(response));

        strategy.select(CTX, List.of(A, B));

        assertThat(BanditStrategy.currentDecisionId()).isEqualTo("decision-xyz");
        assertThat(BanditStrategy.callStartMs()).isNotNull();
    }

    @Test
    void strategyNameIsBandit() {
        assertThat(strategy.name()).isEqualTo("bandit");
    }

    // ── Fallback paths ────────────────────────────────────────────────────────

    @Test
    void fallsBackToWeightedRandomWhenPolicyServiceUnavailable() {
        when(policyClient.decide(any())).thenReturn(Optional.empty());

        RoutingDecision decision = strategy.select(CTX, List.of(A, B));

        // Falls back to weighted-random — candidate is one of A or B.
        assertThat(List.of(A, B)).contains(decision.candidate());
        // ThreadLocal is NOT set on fallback — so there's nothing to reward.
        assertThat(BanditStrategy.currentDecisionId()).isNull();
    }

    @Test
    void fallsBackWhenPolicyServiceThrows() {
        when(policyClient.decide(any())).thenThrow(new RuntimeException("connection refused"));

        RoutingDecision decision = strategy.select(CTX, List.of(A, B));

        assertThat(List.of(A, B)).contains(decision.candidate());
        assertThat(BanditStrategy.currentDecisionId()).isNull();
    }

    @Test
    void fallsBackWhenChoiceNotInCandidateList() {
        PolicyDecideResponse badChoice = new PolicyDecideResponse(
                "decision-bad", "unknown:model", java.util.Map.of(), false);
        when(policyClient.decide(any())).thenReturn(Optional.of(badChoice));

        RoutingDecision decision = strategy.select(CTX, List.of(A, B));

        // Falls back to weighted-random for the unknown choice
        assertThat(List.of(A, B)).contains(decision.candidate());
    }

    // ── ThreadLocal lifecycle ─────────────────────────────────────────────────

    @Test
    void clearDecisionIdRemovesThreadLocalState() {
        PolicyDecideResponse response = new PolicyDecideResponse(
                "decision-1", A.id(), java.util.Map.of(), false);
        when(policyClient.decide(any())).thenReturn(Optional.of(response));

        strategy.select(CTX, List.of(A, B));
        assertThat(BanditStrategy.currentDecisionId()).isNotNull();

        BanditStrategy.clearDecisionId();
        assertThat(BanditStrategy.currentDecisionId()).isNull();
        assertThat(BanditStrategy.callStartMs()).isNull();
    }

    // ── Task type classification is forwarded ─────────────────────────────────

    @Test
    void classifiesCodingMessageAsCodeTask() {
        PolicyDecideResponse response = new PolicyDecideResponse(
                "d1", A.id(), java.util.Map.of(), false);
        when(policyClient.decide(any())).thenReturn(Optional.of(response));

        RoutingContext codeCtx = RoutingContext.of("chat-smart", "tenant-1",
                List.of(new ChatMessage("user", "Write a function to sort a list")));

        // Capture the request sent to the policy service to verify task_type
        final String[] capturedTaskType = new String[1];
        when(policyClient.decide(any())).thenAnswer(inv -> {
            PolicyDecideRequest req = inv.getArgument(0);
            capturedTaskType[0] = req.taskType();
            return Optional.of(response);
        });

        strategy.select(codeCtx, List.of(A, B));
        assertThat(capturedTaskType[0]).isEqualTo("code");
    }

    // ── LinUCB feature vector ─────────────────────────────────────────────────

    @Test
    void sendsFeatureVectorInContextMap() {
        PolicyDecideResponse response = new PolicyDecideResponse(
                "d1", A.id(), java.util.Map.of(), false);

        @SuppressWarnings("unchecked")
        final Map<String, Double>[] capturedCtx = new Map[1];
        when(policyClient.decide(any())).thenAnswer(inv -> {
            PolicyDecideRequest req = inv.getArgument(0);
            capturedCtx[0] = req.context();
            return Optional.of(response);
        });

        RoutingContext codeCtx = RoutingContext.of("chat-smart", "tenant-1",
                List.of(new ChatMessage("user", "Write a function to sort a list")));
        strategy.select(codeCtx, List.of(A, B));

        assertThat(capturedCtx[0]).isNotNull();
        assertThat(capturedCtx[0]).containsKey("log_prompt_length");
        assertThat(capturedCtx[0].get("is_code")).isEqualTo(1.0);
        assertThat(capturedCtx[0].get("is_chat")).isEqualTo(0.0);
        assertThat(capturedCtx[0].get("is_summarize")).isEqualTo(0.0);
        assertThat(capturedCtx[0].get("is_extract")).isEqualTo(0.0);
    }

    @Test
    void logPromptLengthIsNaturalLogOfTokenCount() {
        PolicyDecideResponse response = new PolicyDecideResponse(
                "d1", A.id(), java.util.Map.of(), false);

        final double[] capturedLogLen = new double[1];
        when(policyClient.decide(any())).thenAnswer(inv -> {
            PolicyDecideRequest req = inv.getArgument(0);
            capturedLogLen[0] = req.context().get("log_prompt_length");
            return Optional.of(response);
        });

        // "Hello" = 5 chars → 1 token → log(1) = 0
        // "Hello, how are you?" = 19 chars → 4 tokens → log(4) ≈ 1.386
        RoutingContext ctx = RoutingContext.of("chat-smart", "tenant-1",
                List.of(new ChatMessage("user", "Hello, how are you?")));
        strategy.select(ctx, List.of(A, B));

        int estimatedTokens = 19 / 4;  // = 4
        double expected = Math.log(Math.max(1, estimatedTokens));
        assertThat(capturedLogLen[0]).isEqualTo(expected);
    }
}
