package io.illg.gateway.api;

import io.illg.gateway.identity.IdentityBundle;
import io.illg.gateway.identity.IdentityResolver;
import io.illg.gateway.routing.bandit.PolicyClient;
import io.illg.gateway.tenancy.AuthProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Slice tests for {@link FeedbackController}.
 *
 * <p>Auth strategy: each test passes {@code Authorization: Bearer <UUID>} in the request header.
 * {@link #setupAuth()} configures the mock {@link IdentityResolver} to parse the token as a UUID and
 * return an {@link IdentityBundle} with that UUID as the keyId. This gives every test its own
 * rate-limit window in the controller's Caffeine cache, preventing cross-test bleed.
 */
@org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability   // the intake gate (a Filter component in this slice) needs a MeterRegistry
@WebMvcTest(FeedbackController.class)
@Import(io.illg.gateway.config.SecurityConfig.class)
class FeedbackControllerTest {

    @Autowired MockMvc mockMvc;

    @Autowired FeedbackController controller;

    /**
     * Reward dispatch is async (bounded single writer in the controller). Draining after EVERY test
     * means no reward thread can cross a test boundary and land on the next test's reset mock —
     * the exact order-dependent flake this replaces (verifyNoInteractions seeing a stray late call).
     */
    @org.junit.jupiter.api.AfterEach
    void drainRewards() {
        controller.awaitRewards();
    }

    @MockitoBean IdentityResolver identityResolver;
    @MockitoBean AuthProperties   authProperties;
    @MockitoBean PolicyClient     policyClient;

    @BeforeEach
    void setupAuth() {
        when(identityResolver.resolve(anyString())).thenAnswer(inv -> {
            String token = inv.getArgument(0);
            UUID keyId;
            try {
                keyId = UUID.fromString(token);
            } catch (IllegalArgumentException e) {
                return Optional.empty();
            }
            return Optional.of(new IdentityBundle(keyId, true, null, null, null,
                    IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE,
                    IdentityBundle.Limits.NONE, Map.of(), List.of()));
        });
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    /** Each call produces a unique UUID token → independent rate-limit window in the controller. */
    private static String freshToken() {
        return UUID.randomUUID().toString();
    }

    private static String body(String decisionId, int rating) {
        return """
               {"decision_id":"%s","rating":%d}
               """.formatted(decisionId, rating).strip();
    }

    // ── happy path ────────────────────────────────────────────────────────────

    @Test
    void thumbsUpReturns202() throws Exception {
        mockMvc.perform(post("/v1/feedback")
                .header("Authorization", "Bearer " + freshToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("dec-001", 1)))
               .andExpect(status().isAccepted())
               .andExpect(jsonPath("$.accepted").value(true));
    }

    @Test
    void thumbsDownReturns202() throws Exception {
        mockMvc.perform(post("/v1/feedback")
                .header("Authorization", "Bearer " + freshToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("dec-002", -1)))
               .andExpect(status().isAccepted())
               .andExpect(jsonPath("$.accepted").value(true));
    }

    @Test
    void thumbsUpFiresRewardWithScoreOne() throws Exception {
        String decisionId = "dec-score-1";
        mockMvc.perform(post("/v1/feedback")
                .header("Authorization", "Bearer " + freshToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(decisionId, 1)))
               .andExpect(status().isAccepted());

        controller.awaitRewards();   // deterministic drain, not a sleep
        verify(policyClient).reward(argThat(r ->
                r.decisionId().equals(decisionId)
                && r.reward() == 1.0
                && r.qualityScore() == 1.0));
    }

    @Test
    void thumbsDownFiresRewardWithScoreZero() throws Exception {
        String decisionId = "dec-score-0";
        mockMvc.perform(post("/v1/feedback")
                .header("Authorization", "Bearer " + freshToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(decisionId, -1)))
               .andExpect(status().isAccepted());

        controller.awaitRewards();   // deterministic drain, not a sleep
        verify(policyClient).reward(argThat(r ->
                r.decisionId().equals(decisionId)
                && r.reward() == 0.0
                && r.qualityScore() == 0.0));
    }

    // ── input validation ──────────────────────────────────────────────────────

    @Test
    void ratingZeroReturns400() throws Exception {
        mockMvc.perform(post("/v1/feedback")
                .header("Authorization", "Bearer " + freshToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("dec-003", 0)))
               .andExpect(status().isBadRequest());
    }

    @Test
    void ratingTwoReturns400() throws Exception {
        mockMvc.perform(post("/v1/feedback")
                .header("Authorization", "Bearer " + freshToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("dec-004", 2)))
               .andExpect(status().isBadRequest());
    }

    @Test
    void blankDecisionIdReturns400() throws Exception {
        mockMvc.perform(post("/v1/feedback")
                .header("Authorization", "Bearer " + freshToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"decision_id":"","rating":1}
                        """))
               .andExpect(status().isBadRequest());
    }

    @Test
    void missingDecisionIdReturns400() throws Exception {
        mockMvc.perform(post("/v1/feedback")
                .header("Authorization", "Bearer " + freshToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"rating":1}
                        """))
               .andExpect(status().isBadRequest());
    }

    @Test
    void missingRatingReturns400() throws Exception {
        mockMvc.perform(post("/v1/feedback")
                .header("Authorization", "Bearer " + freshToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"decision_id":"dec-005"}
                        """))
               .andExpect(status().isBadRequest());
    }

    // ── rate limiting ─────────────────────────────────────────────────────────

    @Test
    void sixthFeedbackCallReturns429() throws Exception {
        // Single token → same keyId → shared rate-limit window across all 6 calls
        String token = freshToken();
        String content = body("dec-rl", 1);

        for (int i = 0; i < FeedbackController.FEEDBACK_RPM_LIMIT; i++) {
            mockMvc.perform(post("/v1/feedback")
                    .header("Authorization", "Bearer " + token)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(content))
                   .andExpect(status().isAccepted());
        }

        mockMvc.perform(post("/v1/feedback")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(content))
               .andExpect(status().isTooManyRequests())
               .andExpect(header().exists("Retry-After"))
               .andExpect(jsonPath("$.error.type").value("rate_limit_error"));
    }

    @Test
    void rateLimitIsPerKey() throws Exception {
        // Exhaust key A's window, verify key B's window is unaffected
        String tokenA = freshToken();
        String tokenB = freshToken();
        String content = body("dec-perkey", 1);

        for (int i = 0; i < FeedbackController.FEEDBACK_RPM_LIMIT; i++) {
            mockMvc.perform(post("/v1/feedback")
                    .header("Authorization", "Bearer " + tokenA)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(content))
                   .andExpect(status().isAccepted());
        }

        mockMvc.perform(post("/v1/feedback")
                .header("Authorization", "Bearer " + tokenB)
                .contentType(MediaType.APPLICATION_JSON)
                .content(content))
               .andExpect(status().isAccepted());
    }

    // ── guard: bad input never reaches PolicyClient ────────────────────────────

    @Test
    void invalidRatingDoesNotCallPolicyClient() throws Exception {
        mockMvc.perform(post("/v1/feedback")
                .header("Authorization", "Bearer " + freshToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("dec-006", 0)))
               .andExpect(status().isBadRequest());

        verifyNoInteractions(policyClient);
    }
}
