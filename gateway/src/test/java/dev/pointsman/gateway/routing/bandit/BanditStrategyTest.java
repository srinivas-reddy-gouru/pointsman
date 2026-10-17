package dev.pointsman.gateway.routing.bandit;

import dev.pointsman.gateway.api.dto.ChatMessage;
import dev.pointsman.gateway.routing.RoutingOutcome;
import dev.pointsman.gateway.routing.bandit.ThompsonSampling.Beta;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import dev.pointsman.gateway.routing.strategy.RoutingContext;
import dev.pointsman.gateway.routing.strategy.RoutingDecision;
import dev.pointsman.gateway.routing.strategy.WeightedRandomStrategy;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * WP3 1b: the bandit samples IN-PROCESS from the parameter snapshot — no policy call, no network,
 * gateway-minted decision ids, and the sampling key riding the decision so rewards self-describe.
 */
class BanditStrategyTest {

    private static final RouteCandidate A = RouteCandidate.of("openai", "gpt-4o-mini");
    private static final RouteCandidate B = RouteCandidate.of("anthropic", "claude-haiku-4-5");

    private static final RoutingContext CTX = RoutingContext.of("chat-smart", "tenant-1",
            List.of(new ChatMessage("user", "Hello, how are you?")));

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final BanditParametersRegistry parameters =
            new BanditParametersRegistry(mock(PolicyClient.class), meters);
    private final BanditStrategy strategy =
            new BanditStrategy(parameters, new WeightedRandomStrategy(), meters, null,
            new ExplorationProperties(0.0, null), 0.5);

    private double decisions(String provenance) {
        return meters.counter("gateway.bandit.decisions", "provenance", provenance).count();
    }

    // ── In-process sampling under published parameters ────────────────────────

    @Test
    void selectsTheDominantArmUnderPublishedPosteriors() {
        // Beta(999,1) vs Beta(1,999): P(B\u2019s draw beating A\u2019s) is astronomically small.
        parameters.swap(new BanditParameters(7, Map.of(
                "tenant-1:chat|ls=ts2", Map.of(A.id(), new Beta(999, 1), B.id(), new Beta(1, 999))),
                System.currentTimeMillis()));

        for (int i = 0; i < 20; i++) {
            RoutingDecision decision = strategy.select(CTX, List.of(A, B));
            assertThat(decision.candidate()).isEqualTo(A);
            assertThat(decision.strategy()).isEqualTo(BanditStrategy.NAME);
            assertThat(decision.decisionId()).isNotNull();          // gateway-minted
            assertThat(decision.samplingKey()).isEqualTo("tenant-1:chat|ls=ts2");
            assertThat(decision.provenance()).isEqualTo(BanditStrategy.PROVENANCE_POSTERIOR);
        }
        assertThat(decisions("posterior")).isEqualTo(20.0);
        assertThat(decisions("uniform_prior")).isZero();
    }

    /**
     * F08 (September 2026 review): a known deprecation weight is recovered FROM THE LOG under
     * simulated traffic, and every decision carries the context it was made with (F03).
     */
    @Test
    void aKnownDeprecationWeightIsRecoveredFromTheLog() throws Exception {
        java.util.List<dev.pointsman.gateway.routing.DecisionLogEntry> rows =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        dev.pointsman.gateway.routing.DecisionLogRepository repo =
                mock(dev.pointsman.gateway.routing.DecisionLogRepository.class);
        org.mockito.Mockito.doAnswer(inv -> { rows.add(inv.getArgument(0)); return inv.getArgument(0); })
                .when(repo).save(org.mockito.ArgumentMatchers.any());
        dev.pointsman.gateway.routing.DecisionLogger logger = new dev.pointsman.gateway.routing.DecisionLogger(
                repo, new com.fasterxml.jackson.databind.ObjectMapper(), meters, 1.0, 1_000, 1_000);
        BanditStrategy logged = new BanditStrategy(parameters, new WeightedRandomStrategy(), meters, logger,
                new ExplorationProperties(0.0, null), 0.37);
        RouteCandidate deprecated = new RouteCandidate(B.id(), B.providerName(), B.model(), 1, true);
        try {
            for (int i = 0; i < 50; i++) {
                RoutingDecision d = logged.select(CTX, List.of(A, deprecated));
                assertThat(d.context()).as("the decision carries its context").isNotNull();
                assertThat(d.context().taskType()).isEqualTo("chat");
                assertThat(d.context().x()).hasSize(LinTSFeatures.D);
            }
            logger.awaitIdle(java.time.Duration.ofSeconds(5));
        } finally {
            logger.stop();
        }
        assertThat(rows).hasSize(50);
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        for (var row : rows) {
            var record = json.readTree(row.context());
            assertThat(record.get("selection_weights").get(B.id()).asDouble())
                    .as("the configured penalty, read back from the row").isEqualTo(0.37);
            assertThat(record.get("selection_weights").get(A.id()).asDouble()).isEqualTo(1.0);
            assertThat(record.get("candidates")).extracting(com.fasterxml.jackson.databind.JsonNode::asText)
                    .containsExactly(A.id(), B.id());
            assertThat(row.propensity()).as("cold start with a penalty: not 1/n").isNull();
        }
    }

    @Test
    void decisionIdsAreMintedFreshPerDecision() {
        parameters.swap(new BanditParameters(1, Map.of(
                "tenant-1:chat|ls=ts2", Map.of(A.id(), new Beta(9, 1), B.id(), new Beta(1, 9))),
                System.currentTimeMillis()));
        String first  = strategy.select(CTX, List.of(A, B)).decisionId();
        String second = strategy.select(CTX, List.of(A, B)).decisionId();
        assertThat(first).isNotEqualTo(second);
    }

    // ── Cold start: parameters absent is the sampler\u2019s own Beta(1,1) prior ───

    @Test
    void samplesUnderUniformPriorsWhenNothingEverPublished() {
        RoutingDecision decision = strategy.select(CTX, List.of(A, B));   // no swap: snapshot null

        assertThat(List.of(A, B)).contains(decision.candidate());
        assertThat(decision.strategy()).isEqualTo(BanditStrategy.NAME);   // still THE bandit path
        // The 1b behavior change, pinned: cold-start decisions are reward-correlatable too —
        // learning bootstraps from them (Beta(1,1) is the learner\u2019s own cold-start prior).
        assertThat(RoutingOutcome.from(decision, 1L).decisionId()).isNotNull();
        assertThat(decision.samplingKey()).isEqualTo("tenant-1:chat|ls=ts2");
        // 1c: attributed, tagged, distinguishable — degraded never masquerades as learned.
        assertThat(decision.provenance()).isEqualTo(BanditStrategy.PROVENANCE_UNIFORM_PRIOR);
        assertThat(decisions("uniform_prior")).isEqualTo(1.0);
        assertThat(decisions("posterior")).isZero();
    }

    @Test
    void unpublishedKeyCountsAsDefaultPriorsEvenWithASnapshotPresent() {
        parameters.swap(new BanditParameters(3, Map.of(
                "OTHER-tenant:chat|ls=ts2", Map.of(A.id(), new Beta(5, 5))), System.currentTimeMillis()));

        RoutingDecision decision = strategy.select(CTX, List.of(A, B));

        assertThat(decision.provenance()).isEqualTo(BanditStrategy.PROVENANCE_UNIFORM_PRIOR);
        assertThat(decisions("uniform_prior")).isEqualTo(1.0);
    }

    @Test
    void classifierDrivesTheSamplingKey() {
        RoutingContext codeCtx = RoutingContext.of("chat-smart", "tenant-1",
                List.of(new ChatMessage("user", "Write a function to sort a list")));

        RoutingDecision decision = strategy.select(codeCtx, List.of(A, B));

        assertThat(decision.samplingKey()).isEqualTo("tenant-1:code|ls=ts2");
    }

    @Test
    void aCallerHintOutranksTheClassifier() {
        // The message classifies as "code"; the caller says "reasoning". The caller knows the
        // workload, the regex only guesses - the hint must win or a bake-off's task labels
        // collapse into whatever the regexes see (the 3000-request one-posterior finding).
        RoutingContext hinted = RoutingContext.of("chat-smart", "tenant-1",
                List.of(new ChatMessage("user", "Write a function to sort a list")), "reasoning");

        RoutingDecision decision = strategy.select(hinted, List.of(A, B));

        assertThat(decision.samplingKey()).isEqualTo("tenant-1:reasoning|ls=ts2");
        // The reward wire carries the DECISION's key BY VALUE (RoutingOutcome.from copies
        // decision.samplingKey(); RewardReporter reads outcome.samplingKey(); nothing on the
        // reward path re-classifies). This assertion pins the copy for a HINTED key, because the
        // failure it guards is exactly the silent one: a reward path that re-derived the task
        // type from the messages would sample from :reasoning and pay :chat - the sampled
        // posterior never learns, the paid one is polluted by decisions it never made.
        assertThat(RoutingOutcome.from(decision, 1L).samplingKey())
                .isEqualTo("tenant-1:reasoning|ls=ts2");
    }

    // ── The 1a fallback seam, intact ──────────────────────────────────────────

    @Test
    void unexpectedInternalErrorFallsBackToWeightedRandom() {
        BanditParametersRegistry broken = mock(BanditParametersRegistry.class);
        when(broken.current()).thenThrow(new IllegalStateException("boom"));
        BanditStrategy failing = new BanditStrategy(broken, new WeightedRandomStrategy(), meters, null,
                new ExplorationProperties(0.0, null), 0.5);

        RoutingDecision decision = failing.select(CTX, List.of(A, B));

        assertThat(List.of(A, B)).contains(decision.candidate());
        assertThat(decision.strategy()).isEqualTo("weighted-random");
        // Fallback decisions still carry NO reward-correlatable id — the 1a seam, unchanged.
        assertThat(RoutingOutcome.from(decision, 1L).decisionId()).isNull();
    }

    @Test
    void strategyNameIsBandit() {
        assertThat(strategy.name()).isEqualTo("bandit");
    }

    // ── R4: the exploration floor — the never-abandon backstop ───────────────

    @Test
    void aVeryConfidentBadArmIsStillSelectedAtApproximatelyTheFloorRate() {
        // Posterior says B is hopeless — without the floor, B effectively never samples.
        parameters.swap(new BanditParameters(1, Map.of(
                "tenant-1:chat|ls=ts2", Map.of(A.id(), new Beta(999, 1), B.id(), new Beta(1, 999))),
                System.currentTimeMillis()));
        BanditStrategy floored = new BanditStrategy(parameters, new WeightedRandomStrategy(),
                meters, null, new ExplorationProperties(0.2, null), 0.5);   // test-high ε for tight stats

        int n = 4000;
        int bPicks = 0;
        int floorPicks = 0;
        for (int i = 0; i < n; i++) {
            RoutingDecision d = floored.select(CTX, List.of(A, B));
            if (d.candidate().equals(B)) {
                bPicks++;
            }
            if (BanditStrategy.PROVENANCE_EXPLORATION_FLOOR.equals(d.provenance())) {
                floorPicks++;
            }
        }
        // B is chosen ≈ ε/n_arms = 0.10 of the time (±4σ ≈ ±0.02): the backstop guarantees it.
        assertThat(bPicks / (double) n).isBetween(0.06, 0.14);
        // The floor fires ≈ ε of the time, each pick attributed with its own provenance.
        assertThat(floorPicks / (double) n).isBetween(0.15, 0.25);
        assertThat(meters.counter("gateway.bandit.decisions",
                "provenance", "exploration_floor").count()).isEqualTo(floorPicks);
    }

    @Test
    void floorZeroNeverFiresAndPerTenantOverrideApplies() {
        parameters.swap(new BanditParameters(1, Map.of(
                "tenant-1:chat|ls=ts2", Map.of(A.id(), new Beta(999, 1), B.id(), new Beta(1, 999))),
                System.currentTimeMillis()));
        // Default 0 but tenant-1 overridden to certainty: EVERY pick is a floor pick.
        BanditStrategy tenantFloored = new BanditStrategy(parameters, new WeightedRandomStrategy(),
                meters, null, new ExplorationProperties(0.0, Map.of("tenant-1", 1.0)), 0.5);
        RoutingDecision d = tenantFloored.select(CTX, List.of(A, B));
        assertThat(d.provenance()).isEqualTo(BanditStrategy.PROVENANCE_EXPLORATION_FLOOR);
        assertThat(RoutingOutcome.from(d, 1L).decisionId()).isNotNull();   // rewards still flow

        // And the pinned-off strategy (ε=0) never produces a floor pick (20 posterior draws).
        for (int i = 0; i < 20; i++) {
            assertThat(strategy.select(CTX, List.of(A, B)).provenance())
                    .isNotEqualTo(BanditStrategy.PROVENANCE_EXPLORATION_FLOOR);
        }
    }

    // ── 1c: state-change-loud, never per-request ─────────────────────────────

    @Test
    void blindServingWarnsOnceOnEntryAndInfosOnceOnRecovery() {
        ch.qos.logback.classic.Logger banditLog =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(BanditStrategy.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> captured =
                new ch.qos.logback.core.read.ListAppender<>();
        captured.start();
        banditLog.addAppender(captured);
        try {
            // Three blind decisions (no snapshot at all) → exactly ONE WARN, not three.
            strategy.select(CTX, List.of(A, B));
            strategy.select(CTX, List.of(A, B));
            strategy.select(CTX, List.of(A, B));
            long warns = captured.list.stream()
                    .filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN
                            && e.getFormattedMessage().contains("UNIFORM-RANDOM"))
                    .count();
            assertThat(warns).isEqualTo(1);

            // Parameters arrive → first posterior-capable decision INFOs recovery, once.
            parameters.swap(new BanditParameters(9, Map.of(
                    "tenant-1:chat|ls=ts2", Map.of(A.id(), new Beta(9, 1), B.id(), new Beta(1, 9))),
                    System.currentTimeMillis()));
            strategy.select(CTX, List.of(A, B));
            strategy.select(CTX, List.of(A, B));
            long infos = captured.list.stream()
                    .filter(e -> e.getLevel() == ch.qos.logback.classic.Level.INFO
                            && e.getFormattedMessage().contains("recovered from blind serving"))
                    .count();
            assertThat(infos).isEqualTo(1);

            // A single unpublished KEY under a healthy snapshot is normal cold-start for a new
            // tenant — attributed and counted, deliberately NOT a new WARN.
            RoutingContext newTenant = RoutingContext.of("chat-smart", "brand-new-tenant",
                    List.of(new ChatMessage("user", "Hello, how are you?")));
            RoutingDecision coldKey = strategy.select(newTenant, List.of(A, B));
            assertThat(coldKey.provenance()).isEqualTo(BanditStrategy.PROVENANCE_UNIFORM_PRIOR);
            long warnsAfter = captured.list.stream()
                    .filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
                    .count();
            assertThat(warnsAfter).isEqualTo(1);   // still just the one from global blindness
        } finally {
            banditLog.detachAppender(captured);
        }
    }
    // ── Ruling T: the randomness seam ─────────────────────────────────────────

    /**
     * Ruling T — proves the SEAM works, deliberately NOT a flake reproduction (Thompson's tests
     * never flaked; it is seamed as the proven-identical twin of LinTS's gap). Two identically
     * seeded strategies must produce the IDENTICAL decision sequence across all three draw sites —
     * the exploration-floor gate, the floor's uniform pick, and the posterior sampling. Any ambient
     * randomness left behind any of the three breaks the equality.
     */
    /**
     * A8a (accountable-bandit campaign, 17 Oct 2026), the isolation control at the decision: another tenant's learning
     * - here the opposite belief, held strongly - changes no decision of this tenant, draw for draw, because a decision
     * reads only its own (tenant, task, composition, semantics) key. The premise is checked too: the other tenant's own
     * decisions DO change.
     */
    @Test
    void a8a_anotherTenantLearningStronglyChangesNoDecisionOfThisTenant() {
        Map<String, Beta> mine = Map.of(A.id(), new Beta(6, 5), B.id(), new Beta(5, 6));
        RoutingContext other = RoutingContext.of("chat-smart", "tenant-2",
                List.of(new ChatMessage("user", "Hello, how are you?")));
        parameters.swap(new BanditParameters(1, Map.of("tenant-1:chat|ls=ts2", mine,
                "tenant-2:chat|ls=ts2", Map.of(A.id(), new Beta(2, 2), B.id(), new Beta(2, 2))), System.currentTimeMillis()));
        java.util.List<String> before = sequence(CTX, 7);
        java.util.List<String> otherBefore = sequence(other, 7);
        parameters.swap(new BanditParameters(2, Map.of("tenant-1:chat|ls=ts2", mine,
                "tenant-2:chat|ls=ts2", Map.of(A.id(), new Beta(1, 999), B.id(), new Beta(999, 1))),
                System.currentTimeMillis()));
        assertThat(sequence(CTX, 7)).as("tenant-1's decisions, draw for draw").containsExactlyElementsOf(before);
        assertThat(sequence(other, 7)).as("the premise: tenant-2 really changed").isNotEqualTo(otherBefore);
    }

    private java.util.List<String> sequence(RoutingContext ctx, long seed) {
        java.util.Random rng = new java.util.Random(seed);
        BanditStrategy s = new BanditStrategy(parameters, new WeightedRandomStrategy(), meters, null,
                new ExplorationProperties(0.3, null), 0.5, () -> rng);
        java.util.List<String> out = new java.util.ArrayList<>();
        for (int i = 0; i < 200; i++) {
            RoutingDecision d = s.select(ctx, List.of(A, B));
            out.add(d.candidate().id() + "|" + d.provenance());
        }
        return out;
    }

    @Test
    void identicallySeededStrategiesProduceIdenticalDecisionSequences() {
        // OVERLAPPING posteriors — deliberately, and load-bearing: with strongly separated Betas
        // the posterior draw picks the same winner regardless of RNG, and this pin went GREEN under
        // a seam-revert mutation of the sampling site (proven weak, then fixed). Near-50/50 Betas
        // make every draw site's randomness drive the sequence, so ambient RNG at ANY of the three
        // sites diverges the two sequences almost surely within 200 picks.
        parameters.swap(new BanditParameters(1, Map.of(
                "tenant-1:chat|ls=ts2", Map.of(A.id(), new Beta(6, 5), B.id(), new Beta(5, 6))),
                System.currentTimeMillis()));

        java.util.Random seedOne = new java.util.Random(7);
        java.util.Random seedTwo = new java.util.Random(7);
        // floor 0.3 so the floor gate + uniform floor pick draw on every iteration too
        BanditStrategy first = new BanditStrategy(parameters, new WeightedRandomStrategy(),
                meters, null, new ExplorationProperties(0.3, null), 0.5, () -> seedOne);
        BanditStrategy second = new BanditStrategy(parameters, new WeightedRandomStrategy(),
                meters, null, new ExplorationProperties(0.3, null), 0.5, () -> seedTwo);

        java.util.List<String> firstSeq = new java.util.ArrayList<>();
        java.util.List<String> secondSeq = new java.util.ArrayList<>();
        for (int i = 0; i < 200; i++) {
            RoutingDecision d1 = first.select(CTX, List.of(A, B));
            RoutingDecision d2 = second.select(CTX, List.of(A, B));
            firstSeq.add(d1.candidate().id() + "|" + d1.provenance());
            secondSeq.add(d2.candidate().id() + "|" + d2.provenance());
        }
        assertThat(firstSeq)
                .as("same seed ⇒ same draws at ALL THREE seam sites (floor gate, floor pick, sampling)")
                .containsExactlyElementsOf(secondSeq);
        // sanity: the sequence genuinely exercises both provenance paths under floor 0.3
        assertThat(firstSeq.stream().anyMatch(s -> s.endsWith(BanditStrategy.PROVENANCE_EXPLORATION_FLOOR))).isTrue();
        assertThat(firstSeq.stream().anyMatch(s -> s.endsWith(BanditStrategy.PROVENANCE_POSTERIOR))).isTrue();
    }

}
