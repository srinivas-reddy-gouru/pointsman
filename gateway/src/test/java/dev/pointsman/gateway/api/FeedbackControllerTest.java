package dev.pointsman.gateway.api;

import dev.pointsman.gateway.identity.IdentityBundle;
import dev.pointsman.gateway.identity.IdentityResolver;
import dev.pointsman.gateway.routing.bandit.RewardReporter;
import dev.pointsman.gateway.tenancy.AuthProperties;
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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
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
// KeyFormat is imported as a bean below and this slice does not load the test profile, so the
// key environment has to arrive here the way the pepper does elsewhere: as a property. Without
// it the format refuses to start, which is the behaviour a deployment that forgot it gets.
@WebMvcTest(value = FeedbackController.class, properties = "pointsman.auth.key-environment=test")
@Import({dev.pointsman.gateway.config.SecurityConfig.class, dev.pointsman.gateway.identity.KeyFormat.class})
class FeedbackControllerTest {

    /** The shipped default of pointsman.bandit.feedback-rpm-limit - the anti-poisoning floor. */
    private static final int DEFAULT_FEEDBACK_RPM_LIMIT = 5;

    // V37 semantics: SecurityConfig wires the recorder; the slice has no DataSource, so mock it.
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    dev.pointsman.gateway.identity.LastUsedRecorder lastUsedRecorder;

    @Autowired MockMvc mockMvc;

    @Autowired FeedbackController controller;

    @MockitoBean IdentityResolver identityResolver;
    @MockitoBean AuthProperties   authProperties;
    @MockitoBean RewardReporter   rewardReporter;

    @BeforeEach
    void setupAuth() {
        when(identityResolver.resolve(anyString())).thenAnswer(inv -> {
            // V35: tokens are format-valid (not UUIDs) - derive a stable keyId from the token,
            // preserving the one property this stub exists for: unique token, unique window.
            String token = inv.getArgument(0);
            UUID keyId = UUID.nameUUIDFromBytes(token.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return Optional.of(dev.pointsman.gateway.identity.TestBundles.bundle(keyId, true, null, null, null, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, IdentityBundle.Limits.NONE, List.of()));
        });
    }

    // -- helpers ---------------------------------------------------------------

    /** Each call produces a unique UUID token -> independent rate-limit window in the controller. */
    private static String freshToken() {
        // V35: the filter parses the format before the mocked resolve - the token must be real
        return dev.pointsman.gateway.identity.TestTokens.token(UUID.randomUUID().toString());
    }

    private static String body(String decisionId, int rating) {
        return """
               {"decision_id":"%s","rating":%d}
               """.formatted(decisionId, rating).strip();
    }

    // -- happy path ------------------------------------------------------------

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

        // WP3 1d: dispatch is synchronous ENQUEUE into the reporter's bounded queue - the
        // controller's contract is "hand the score to the reporter", verified directly.
        verify(rewardReporter).reportFeedback(eq(decisionId), eq(1.0), any(), eq(0L), eq(false));
    }

    @Test
    void thumbsDownFiresRewardWithScoreZero() throws Exception {
        String decisionId = "dec-score-0";
        mockMvc.perform(post("/v1/feedback")
                .header("Authorization", "Bearer " + freshToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(decisionId, -1)))
               .andExpect(status().isAccepted());

        verify(rewardReporter).reportFeedback(eq(decisionId), eq(0.0), any(), eq(0L), eq(false));
    }

    /** ts2: a retraction is its own operation - it withdraws the rating, it is not a rating of zero. */
    @Test
    void aRetractionWithdrawsTheRatingAsItsOwnOperation() throws Exception {
        mockMvc.perform(post("/v1/feedback")
                .header("Authorization", "Bearer " + freshToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision_id\":\"dec-retract\",\"retract\":true,\"revision\":1}"))
               .andExpect(status().isAccepted());
        verify(rewardReporter).reportFeedback(eq("dec-retract"), eq(0.0), any(), eq(1L), eq(true));
    }

    @Test
    void aRetractionCarryingARatingAndARatingMissingBothAreRefused() throws Exception {
        for (String body : new String[] {"{\"decision_id\":\"dec-x\",\"retract\":true,\"rating\":1}",
                "{\"decision_id\":\"dec-x\"}",
                // gateway review (17 Oct 2026): without a revision above the rating's it would collide with revision 0
                // at the learner and be dropped as a conflict after a 202
                "{\"decision_id\":\"dec-x\",\"retract\":true}",
                "{\"decision_id\":\"dec-x\",\"retract\":true,\"revision\":0}"}) {
            mockMvc.perform(post("/v1/feedback")
                    .header("Authorization", "Bearer " + freshToken())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(body))
                   .andExpect(status().isBadRequest());
        }
        verify(rewardReporter, never()).reportFeedback(eq("dec-x"), anyDouble(), any(), anyLong(), anyBoolean());
    }

    // -- input validation ------------------------------------------------------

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

    // -- rate limiting ---------------------------------------------------------

    @Test
    void sixthFeedbackCallReturns429() throws Exception {
        // Single token -> same keyId -> shared rate-limit window across all 6 calls
        String token = freshToken();
        String content = body("dec-rl", 1);

        for (int i = 0; i < DEFAULT_FEEDBACK_RPM_LIMIT; i++) {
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

        for (int i = 0; i < DEFAULT_FEEDBACK_RPM_LIMIT; i++) {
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

    // -- guard: bad input never reaches the reward queue -----------------------

    @Test
    void invalidRatingDoesNotReachTheRewardQueue() throws Exception {
        mockMvc.perform(post("/v1/feedback")
                .header("Authorization", "Bearer " + freshToken())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body("dec-006", 0)))
               .andExpect(status().isBadRequest());

        verifyNoInteractions(rewardReporter);
    }
}
