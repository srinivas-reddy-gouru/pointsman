package dev.pointsman.gateway.security;

import dev.pointsman.gateway.api.dto.Usage;
import dev.pointsman.gateway.registry.TestRegistries;
import dev.pointsman.gateway.routing.RoutingOutcome;
import dev.pointsman.gateway.routing.bandit.BanditStrategy;
import dev.pointsman.gateway.routing.bandit.PolicyClient;
import dev.pointsman.gateway.routing.bandit.RewardComputer;
import dev.pointsman.gateway.routing.bandit.RewardProperties;
import dev.pointsman.gateway.routing.bandit.RewardReporter;
import dev.pointsman.gateway.tenancy.PricingProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * NEW-1 (Phase 0 find) — targeted reward poisoning, RED-FIRST then FIXED. The feedback path used to apply a
 * reward for any {@code decisionId} with no check it belonged to the submitting key, and all anonymous
 * callers share one bucket — so any caller could down-vote another's decisions and poison the bandit.
 *
 * <p><b>Ruling (2026-07-06): verify decision-id↔key ownership.</b> {@link RewardReporter#reportFeedback}
 * now takes the submitter key and applies the reward ONLY if it made the decision. Anonymous feedback
 * (null key) never influences learning. This is the behavioral proof; it was RED before the fix (any key's
 * feedback was applied) and is now GREEN.
 *
 * <p><b>Mutation (remove the ownership check → red):</b> drop the owner/submitter comparison in
 * {@code reportFeedback} and the non-owner's feedback is applied again — the {@code KEY_B} assertion reddens.
 */
@Tag("security-guard")
class AnonRewardPoisoningRedFirstTest {

    private static final UUID KEY_A = UUID.randomUUID();   // the caller who MADE the decision
    private static final UUID KEY_B = UUID.randomUUID();   // an attacker

    private RewardReporter reporter;

    @BeforeEach
    void setUp() {
        reporter = new RewardReporter(
                mock(PolicyClient.class),
                new RewardComputer(new RewardProperties(2000L, 1.0, null, null, null)),
                TestRegistries.ofPricing(new PricingProperties(Map.of())),
                null,   // DecisionLogger — null-guarded in unit fixtures
                new RewardProperties(2000L, 1.0, null, null, null),
                Optional.empty(),
                dev.pointsman.gateway.observability.GatewayTracing.disabled(),
                new SimpleMeterRegistry(),
                8, 1, 10, 1_000, 15, 1_000);
    }

    @AfterEach
    void tearDown() {
        if (reporter != null) {
            reporter.stop();
        }
    }

    private static RoutingOutcome decisionByA() {
        return new RoutingOutcome("dec-A", System.currentTimeMillis(), "openai:gpt-4o-mini",
                BanditStrategy.NAME, "t1:chat", BanditStrategy.PROVENANCE_POSTERIOR, null);
    }

    @Test
    void onlyTheKeyThatMadeADecisionCanRewardIt() {
        reporter.reportAsync(decisionByA(), 10L, "gpt-4o-mini", new Usage(1, 1, 2), "stop", KEY_A);

        assertThat(reporter.reportFeedback("dec-A", 0.0, KEY_B))
                .as("NEW-1: a DIFFERENT key must NOT down-vote A's decision (targeted reward poisoning)")
                .isFalse();
        assertThat(reporter.reportFeedback("dec-A", 1.0, null))
                .as("NEW-1: anonymous feedback must never influence learning")
                .isFalse();
        assertThat(reporter.reportFeedback("dec-A", 1.0, KEY_A))
                .as("NEW-1: the OWNER's feedback IS applied")
                .isTrue();
    }
}
