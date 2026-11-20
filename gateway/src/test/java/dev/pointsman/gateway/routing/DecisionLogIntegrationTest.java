package dev.pointsman.gateway.routing;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * R2 acceptance (1), (2), (5) end-to-end: every decision produces a decision_log row with the
 * correct propensity per the strategy rules; Thompson posterior rows carry the exact snapshot +
 * params version (propensity NULL, reconstructable offline); uniform-prior rows carry exactly
 * 1/n; and the reward columns populate when the reward flows through the 1d correlation path.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class DecisionLogIntegrationTest {

    // Successor of gb3: production sends nothing again after a provider's error answer (RepeatPolicy.EVIDENCE_ONLY, pinned
    // in AmbiguousSendRuleTest and the rewritten contract tests). This class uses error answers to make the ladder hop and
    // examines what a hop does, so it installs the permissive test policy and restores production after every test.
    @org.springframework.beans.factory.annotation.Autowired
    dev.pointsman.gateway.routing.ModelRouter repeatPolicyRouter;

    @org.junit.jupiter.api.BeforeEach
    void permitRepeatsForLadderMechanics() {
        repeatPolicyRouter.setRepeatPolicy(dev.pointsman.gateway.testsupport.RepeatPolicies.PERMIT_ALL);
    }

    @org.junit.jupiter.api.AfterEach
    void restoreProductionRepeatPolicy() {
        repeatPolicyRouter.setRepeatPolicy(dev.pointsman.gateway.routing.RepeatPolicy.EVIDENCE_ONLY);
    }

    @RegisterExtension
    static WireMockExtension wm = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    private static final String PARAMETERS_DOC = """
            {"version": 7, "sampler": "thompson", "keys": {
               "_anon:chat|ls=ts2": {"arms": {
                 "openai:gpt-4o-mini":         {"alpha": 999.0, "beta": 1.0},
                 "anthropic:claude-haiku-4-5": {"alpha": 1.0,   "beta": 999.0}}}}}""";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        // Own H2 database: the profile's shared named H2 is wiped by every later context boot
        // (create-drop on a shared name) — any test that READS the DB brings its own database,
        // same as the identity tests bring their own Postgres.
        registry.add("spring.datasource.url",
                () -> "jdbc:h2:mem:decision-log-test;DB_CLOSE_DELAY=-1;MODE=PostgreSQL");
        registry.add("pointsman.bandit.enabled", () -> "true");
        registry.add("pointsman.bandit.policy-service-url", wm::baseUrl);
        registry.add("pointsman.bandit.params-poll-ms", () -> "200");
        // THE FLOOR IS A THIRD PROVENANCE, AND THIS TEST IS ABOUT THE OTHER TWO.
        // BanditStrategy computes posterior-or-uniform and then, with probability
        // pointsman.bandit.exploration.floor (0.05 by default since 2026-08-30), RETURNS EARLY
        // with a uniform-random pick logged as exploration_floor instead. So roughly one run in
        // twenty, the single request the uniform_prior phase fires below logs the third
        // provenance and its orElseThrow blows up - a coin flip that has been latent since the
        // floor shipped, four days after this test was last edited, and that reds any tier-3
        // gate on any branch. The floor is a separate mechanism with its own provenance and its
        // own pins; pinned to zero here so this test asserts the SHAPES it is about.
        registry.add("pointsman.bandit.exploration.floor", () -> "0");
        registry.add("spring.ai.openai.base-url", wm::baseUrl);
        registry.add("spring.ai.anthropic.base-url", wm::baseUrl);
        registry.add("pointsman.routing.groups.chat-bandit.strategy", () -> "bandit");
        registry.add("pointsman.routing.groups.chat-bandit.candidates[0].provider", () -> "openai");
        registry.add("pointsman.routing.groups.chat-bandit.candidates[0].model", () -> "gpt-4o-mini");
        registry.add("pointsman.routing.groups.chat-bandit.candidates[0].weight", () -> "1");
        registry.add("pointsman.routing.groups.chat-bandit.candidates[1].provider", () -> "anthropic");
        registry.add("pointsman.routing.groups.chat-bandit.candidates[1].model", () -> "claude-haiku-4-5");
        registry.add("pointsman.routing.groups.chat-bandit.candidates[1].weight", () -> "1");
        // A weighted-random group for the exactly-known-propensity row (weights 3:1).
        registry.add("pointsman.routing.groups.chat-wr.strategy", () -> "weighted-random");
        registry.add("pointsman.routing.groups.chat-wr.candidates[0].provider", () -> "openai");
        registry.add("pointsman.routing.groups.chat-wr.candidates[0].model", () -> "gpt-4o-mini");
        registry.add("pointsman.routing.groups.chat-wr.candidates[0].weight", () -> "3");
        registry.add("pointsman.routing.groups.chat-wr.candidates[1].provider", () -> "anthropic");
        registry.add("pointsman.routing.groups.chat-wr.candidates[1].model", () -> "claude-haiku-4-5");
        registry.add("pointsman.routing.groups.chat-wr.candidates[1].weight", () -> "1");
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired DecisionLogRepository decisionLog;
    @Autowired DecisionLogger decisionLogger;

    private static final java.util.concurrent.atomic.AtomicLong SEQ =
            new java.util.concurrent.atomic.AtomicLong();

    private String fire(String model, String prompt) {
        wm.stubFor(get(urlPathEqualTo("/policy/parameters")).willReturn(okJson(PARAMETERS_DOC)));
        wm.stubFor(post(urlPathEqualTo("/policy/reward")).willReturn(okJson("{\"accepted\":true}")));
        wm.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(okJson("""
                {"id":"c1","object":"chat.completion","model":"gpt-4o-mini",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"served"},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":9,"total_tokens":19}}""")));
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        var resp = rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>("""
                        {"model":"%s","messages":[{"role":"user","content":"%s %d"}]}"""
                        .formatted(model, prompt, SEQ.incrementAndGet()), headers), String.class);
        assertThat(resp.getStatusCode().value()).isEqualTo(200);
        return resp.getBody();
    }

    private java.util.Optional<DecisionLogEntry> latestRowFor(String strategy, String provenance) {
        decisionLogger.awaitIdle(Duration.ofSeconds(5));
        return decisionLog.findAll().stream()
                .filter(r -> r.strategy().equals(strategy))
                .filter(r -> provenance == null || provenance.equals(r.provenance()))
                .reduce((a, b) -> b);
    }

    @Test
    void everyDecisionShapeProducesItsCorrectRow() {
        // ── Thompson, posterior provenance: snapshot + version, propensity NULL ──
        // A MARGIN, not a budget: this loop fires a request per attempt and waits for the
        // parameters poll to land, and under estate load the whole class has been observed
        // taking a quarter of an hour of wall time. Ten seconds was enough on a quiet host and
        // nothing else; the assertion is unchanged, only the room it is given.
        await().atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            fire("chat-bandit", "Hello there");
            // Assertion-only inside the await: until the params poll lands, decisions are
            // uniform_prior — assertThat(...).isPresent() keeps awaitility retrying.
            var found = latestRowFor("bandit", "posterior");
            assertThat(found).isPresent();
            DecisionLogEntry row = found.get();
            assertThat(row.propensity()).isNull();                      // reconstructable offline
            assertThat(row.posteriors()).contains("999.0");             // the EXACT snapshot
            assertThat(row.paramsVersion()).isEqualTo(7L);
            assertThat(row.candidates()).contains("openai:gpt-4o-mini")
                    .contains("anthropic:claude-haiku-4-5");            // what COULD have been chosen
            assertThat(row.context()).contains("_anon:chat|ls=ts2");
            assertThat(row.context()).contains("\"learning_semantics\":\"ts2\"");
        });

        // ── Thompson, uniform_prior provenance (unpublished key): exactly 1/n ──
        fire("chat-bandit", "Write a function to sort a list");         // task=code → key unpublished
        DecisionLogEntry uniform = latestRowFor("bandit", "uniform_prior").orElseThrow();
        assertThat(uniform.propensity()).isEqualTo(0.5);                // 1/2 candidates, exact
        assertThat(uniform.posteriors()).contains("\"alpha\":1.0");     // the implied Beta(1,1)

        // ── weighted-random: the chosen arm's EXACT normalized weight (3:1 → .75/.25) ──
        fire("chat-wr", "Hello there");
        DecisionLogEntry wr = latestRowFor("weighted-random", null).orElseThrow();
        assertThat(wr.propensity()).isIn(0.75, 0.25);
        assertThat(wr.action()).isIn("openai:gpt-4o-mini", "anthropic:claude-haiku-4-5");

        // ── R2 acceptance (5) + R3 acceptance (6)(7): the reward joins the row via the 1d
        // path, in [0,1] (feeding R1's binarization unchanged), WITH the per-component breakdown ──
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            DecisionLogEntry rewarded = decisionLog.findAll().stream()
                    .filter(r -> "posterior".equals(r.provenance()) && r.reward() != null)
                    .findFirst().orElseThrow();
            assertThat(rewarded.reward()).isBetween(0.0, 1.0);
            assertThat(rewarded.latencyMs()).isNotNull();
            assertThat(rewarded.costUsd()).isNotNull();
            assertThat(rewarded.rewardComponents())
                    .as("R3: WHY the reward was what it was, per component")
                    .contains("\"latency\"").contains("\"length\"").contains("\"cost\"");
        });
    }

    @Test
    void theRewardRecordsTheServingArmWithoutRewritingTheSamplersPick() {
        // The divergence case (M-SERVED-ARM): the sampler picked one arm, a pre-dispatch
        // elimination (model-keyed rule) walked the ladder, a SIBLING served and earned the
        // reward. Before served_arm, the row's action column silently overstated the picked
        // arm's traffic share for the whole window a rule binds; the (action, propensity) OPE
        // pair must stay the sampler's, so the serving arm gets its OWN column.
        var decision = dev.pointsman.gateway.routing.strategy.RoutingDecision.of(
                dev.pointsman.gateway.routing.strategy.RouteCandidate.of("openai", "gpt-4o-mini"),
                "priority");
        decisionLogger.logStatic(decision, java.util.List.of(
                dev.pointsman.gateway.routing.strategy.RouteCandidate.of("openai", "gpt-4o-mini"),
                dev.pointsman.gateway.routing.strategy.RouteCandidate.of("anthropic", "claude-haiku-4-5")));
        decisionLogger.recordReward(decision.decisionId(), 0.8, 1200L, 0.001,
                java.util.Map.of("latency", 0.8), "anthropic:claude-haiku-4-5");
        decisionLogger.awaitIdle(Duration.ofSeconds(5));

        DecisionLogEntry row = decisionLog.findByDecisionId(decision.decisionId()).orElseThrow();
        assertThat(row.servedArm())
                .as("the arm that EARNED the reward is recorded, not inferred from the pick")
                .isEqualTo("anthropic:claude-haiku-4-5");
        assertThat(row.action())
                .as("the sampler's pick survives: the R2 (action, propensity) pair is never rewritten")
                .isEqualTo("openai:gpt-4o-mini");
    }

    @Test
    void aFailedRequestRewardsTheFloorWithErrorPenaltyInTheLog() {
        // Provider dies for BOTH candidates → the request errors → R3's error_penalty flows:
        // pre-R3 an errored request produced NO reward and the bandit never learned.
        wm.stubFor(get(urlPathEqualTo("/policy/parameters")).willReturn(okJson(PARAMETERS_DOC)));
        wm.stubFor(post(urlPathEqualTo("/policy/reward")).willReturn(okJson("{\"accepted\":true}")));
        wm.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(500)));
        wm.stubFor(post(urlPathEqualTo("/v1/messages"))
                .willReturn(com.github.tomakehurst.wiremock.client.WireMock.aResponse().withStatus(500)));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        var resp = rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>("""
                        {"model":"chat-bandit","messages":[{"role":"user","content":"doomed %d"}]}"""
                        .formatted(SEQ.incrementAndGet()), headers), String.class);
        assertThat(resp.getStatusCode().is2xxSuccessful()).isFalse();   // the request genuinely failed

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            DecisionLogEntry failed = decisionLog.findAll().stream()
                    .filter(r -> r.rewardComponents() != null
                            && r.rewardComponents().contains("error_penalty"))
                    .findFirst().orElseThrow();
            assertThat(failed.reward()).isEqualTo(0.0);   // the floor, despite instant latency
        });
    }
}
