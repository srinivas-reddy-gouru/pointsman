package dev.pointsman.gateway.routing.bandit;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * WP3 1b's SPOF-REMOVAL gate, suite level: the routing decision is sampled in-process from the
 * parameter snapshot, so the Python policy service is a background learner the hot path never
 * calls - killing it stalls learning, never routing.
 *
 * <ol>
 *   <li><b>Learner up:</b> parameters are polled and picked up, requests route by the published
 *       posteriors, {@code /policy/decide} is <b>never called</b> (the canary stub records zero
 *       hits), and the reward wire is SELF-DESCRIBING - (tenant, task_type, arm) name the arm
 *       that actually served (the reward-attribution invariant, verified on the wire).</li>
 *   <li><b>Learner killed mid-life:</b> every {@code /policy/*} endpoint starts resetting
 *       connections; concurrent traffic keeps succeeding on the stale snapshot with zero request
 *       failures, the params-age gauge climbs, and the fetch-failure counter counts - stale
 *       routing, not broken routing.</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BanditKillPythonTest {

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

    private static final String OPENAI_ARM = "openai:gpt-4o-mini";
    private static final String PARAMETERS_DOC = """
            {"version": 42, "sampler": "thompson", "keys": {
               "_anon:chat|ls=ts2": {"arms": {
                 "openai:gpt-4o-mini":         {"alpha": 999.0, "beta": 1.0},
                 "anthropic:claude-haiku-4-5": {"alpha": 1.0,   "beta": 999.0}}}}}""";
    private static final String OPENAI_CHAT_RESPONSE = """
            {"id":"c1","object":"chat.completion","model":"gpt-4o-mini",
             "choices":[{"index":0,"message":{"role":"assistant","content":"served"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":10,"completion_tokens":9,"total_tokens":19}}""";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("pointsman.bandit.enabled", () -> "true");
        registry.add("pointsman.bandit.policy-service-url", wm::baseUrl);
        registry.add("pointsman.bandit.params-poll-ms", () -> "200");
        // The R4 exploration floor (0.05 by default) returns a uniform-random pick with that
        // probability, bypassing the posteriors this class relies on to make openai a near-
        // certain pick. Half of those floor picks land on anthropic, no ladder walks, and the
        // served-by-the-ladder scene reds on X-Attempted-Models: a 2.5 percent coin per run.
        // Same pin cde3bfb6 gave DecisionLogIntegrationTest; this class never got it.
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
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired MeterRegistry meters;

    private static void stubLearnerUp() {
        wm.stubFor(get(urlPathEqualTo("/policy/parameters")).willReturn(okJson(PARAMETERS_DOC)));
        wm.stubFor(post(urlPathEqualTo("/policy/reward")).willReturn(okJson("{\"accepted\":true}")));
        // The canary: if in-process sampling ever regresses to remote decide, this records a hit.
        wm.stubFor(post(urlPathEqualTo("/policy/decide"))
                .willReturn(okJson("{\"decision_id\":\"MUST-NEVER-BE-CALLED\",\"choice\":\"x\","
                        + "\"probabilities\":{},\"exploration\":false}")));
        stubProvider();
    }

    private static void stubProvider() {
        wm.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(okJson(OPENAI_CHAT_RESPONSE)));
    }

    private static final java.util.concurrent.atomic.AtomicLong PROMPT_SEQ =
            new java.util.concurrent.atomic.AtomicLong();

    private ResponseEntity<String> fireRequest() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        // Unique prompt per request: the semantic cache is live in the test profile - an exact
        // HIT would serve without routing, and this test is about the ROUTING path.
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>("""
                        {"model":"chat-bandit","messages":[{"role":"user","content":"Hello there %d"}]}"""
                        .formatted(PROMPT_SEQ.incrementAndGet()), headers), String.class);
    }

    @Test
    @Order(1)
    void inProcessSamplingRoutesByPublishedPosteriorsWithZeroDecideCalls() {
        stubLearnerUp();
        // Parameters arrive via the background poll (200ms cadence).
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(meters.get("gateway.bandit.params.version").gauge().value()).isEqualTo(42.0));

        for (int i = 0; i < 25; i++) {
            ResponseEntity<String> resp = fireRequest();
            assertThat(resp.getStatusCode().value()).isEqualTo(200);
            // Beta(999,1) vs Beta(1,999): every request routes to the openai arm.
            assertThat(resp.getBody()).contains("\"model\":\"gpt-4o-mini\"");
        }

        // THE hot-path property: the routing decision never called the policy service.
        wm.verify(0, postRequestedFor(urlPathEqualTo("/policy/decide")));

        // THE reward-attribution invariant, on the wire: self-describing (tenant, task_type, arm)
        // naming the arm that actually served - no pending-map correlation anywhere.
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                wm.verify(WireMock.moreThanOrExactly(1), postRequestedFor(urlPathEqualTo("/policy/reward"))
                        .withRequestBody(WireMock.containing("\"tenant\":\"_anon\""))
                        .withRequestBody(WireMock.containing("\"task_type\":\"chat\""))
                        .withRequestBody(WireMock.containing("\"arm\":\"" + OPENAI_ARM + "\""))
                        // 1c: the learner knows each reward's ORIGIN - these were learned decisions.
                        .withRequestBody(WireMock.containing("\"decision_provenance\":\"posterior\""))
                        // ts2: the event names the semantics it is learned under, and carries its context
                        .withRequestBody(WireMock.containing("\"learning_semantics\":\"ts2\""))
                        .withRequestBody(WireMock.containing("\"reward_context\":{"))));
    }

    /** The pick (openai, Beta(999,1)) answers 500 before any byte; anthropic streams the answer. */
    private static final String ANTHROPIC_STREAM =
            "event: message_start\n"
          + "data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[],\"model\":\"claude-haiku-4-5\",\"stop_reason\":null,\"stop_sequence\":null,\"usage\":{\"input_tokens\":6,\"output_tokens\":1}}}\n\n"
          + "event: content_block_start\n"
          + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
          + "event: content_block_delta\n"
          + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"served by the ladder\"}}\n\n"
          + "event: content_block_stop\n"
          + "data: {\"type\":\"content_block_stop\",\"index\":0}\n\n"
          + "event: message_delta\n"
          + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":4}}\n\n"
          + "event: message_stop\n"
          + "data: {\"type\":\"message_stop\"}\n\n";

    /**
     * Review finding 8.2, on the wire: when the pick fails before the first byte and the ladder
     * serves from another arm, the success reward names the arm that SERVED and the pick takes the
     * error penalty - the shape the sync path has had since REQ-S9-07. Before the fix the
     * streaming completion callback rewarded a copy of the outcome taken at Flux construction,
     * the pick, and posted no penalty: one reward, naming the wrong arm. Deterministic here
     * because the published posteriors make openai a near-certain pick. It sits in this class
     * because the learner-and-providers WireMock and the two-arm bandit group already exist here,
     * and a new @SpringBootTest configuration is one more context in the estate's heap-bound fork.
     */
    @Test
    @Order(2)
    void aStreamServedByTheLadderRewardsTheServingArmAndPenalizesThePick() throws Exception {
        stubLearnerUp();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(meters.get("gateway.bandit.params.version").gauge().value()).isEqualTo(42.0));
        wm.resetAll();   // the journal too: the reward posts read back below are this scene's only
        wm.stubFor(get(urlPathEqualTo("/policy/parameters")).willReturn(okJson(PARAMETERS_DOC)));
        wm.stubFor(post(urlPathEqualTo("/policy/reward")).willReturn(okJson("{\"accepted\":true}")));
        wm.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse().withStatus(500)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"error\":{\"message\":\"boom\"}}")));
        wm.stubFor(post(urlPathEqualTo("/v1/messages")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "text/event-stream")
                .withBody(ANTHROPIC_STREAM)));
        try {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            ResponseEntity<String> resp = rest.postForEntity(
                    "http://localhost:" + port + "/v1/chat/completions",
                    new HttpEntity<>("""
                            {"model":"chat-bandit","stream":true,
                             "messages":[{"role":"user","content":"served by the ladder %d"}]}"""
                            .formatted(PROMPT_SEQ.incrementAndGet()), headers), String.class);

            // The scene's precondition, disclosed on the response: the ladder walked, anthropic served.
            assertThat(resp.getStatusCode().value()).as(resp.getBody()).isEqualTo(200);
            assertThat(resp.getBody()).contains("[DONE]");
            assertThat(resp.getHeaders().getFirst("X-Attempted-Models"))
                    .as("the pick failed and the ladder walked").isNotNull();
            assertThat(resp.getHeaders().getFirst("X-Served-Provider")).isEqualTo("anthropic");

            // Two rewards belong on the wire for one decision: the served arm's outcome (a real
            // latency) and the failed pick's floor (latency 0, the error penalty's signature).
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                    assertThat(rewardBodies()).as("both the outcome reward and the failed hop's penalty")
                            .hasSizeGreaterThanOrEqualTo(2));
            java.util.List<com.fasterxml.jackson.databind.JsonNode> rewards = rewardBodies();
            var outcomes = rewards.stream().filter(r -> r.path("latency_ms").asLong() > 0).toList();
            var penalties = rewards.stream().filter(r -> r.path("latency_ms").asLong() == 0).toList();
            assertThat(outcomes).as("exactly one outcome reward").hasSize(1);
            assertThat(outcomes.get(0).path("arm").asText())
                    .as("the outcome reward names the arm that SERVED, not the arm that was picked")
                    .isEqualTo("anthropic:claude-haiku-4-5");
            assertThat(penalties).as("exactly one error penalty").hasSize(1);
            assertThat(penalties.get(0).path("arm").asText())
                    .as("the penalty names the pick that failed before the first byte")
                    .isEqualTo(OPENAI_ARM);
            assertThat(penalties.get(0).path("decision_id").asText())
                    .as("both rewards describe the same decision")
                    .isEqualTo(outcomes.get(0).path("decision_id").asText());
        } finally {
            wm.resetAll();
            stubLearnerUp();   // the next phase expects a healthy openai and a live learner
        }
    }

    private java.util.List<com.fasterxml.jackson.databind.JsonNode> rewardBodies() {
        com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();
        return wm.findAll(postRequestedFor(urlPathEqualTo("/policy/reward"))).stream()
                .map(r -> {
                    try {
                        return json.readTree(r.getBodyAsString());
                    } catch (Exception e) {
                        throw new AssertionError("unparseable reward body: " + r.getBodyAsString(), e);
                    }
                })
                .toList();
    }

    @Test
    @Order(3)
    void killingTheLearnerUnderConcurrentLoadBreaksNothing() throws Exception {
        // Ensure phase-1 state (params picked up) even if run in isolation.
        stubLearnerUp();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(meters.get("gateway.bandit.params.version").gauge().value()).isEqualTo(42.0));

        // -- kill -9, WireMock style: every /policy/* call now dies at the socket --
        wm.resetAll();
        stubProvider();   // the provider (a different upstream entirely) stays alive
        wm.stubFor(get(urlPathEqualTo("/policy/parameters"))
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));
        wm.stubFor(post(urlPathEqualTo("/policy/reward"))
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

        double failuresBefore = meters.get("gateway.bandit.params.fetch.failures").counter().count();

        // 40 concurrent requests while the learner is dead: ZERO failures allowed.
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                futures.add(pool.submit(this::fireRequest));
            }
            for (Future<ResponseEntity<String>> f : futures) {
                ResponseEntity<String> resp = f.get();
                assertThat(resp.getStatusCode().value())
                        .as("Python is DOWN - requests must still succeed on the stale snapshot")
                        .isEqualTo(200);
                assertThat(resp.getBody()).contains("\"model\":\"gpt-4o-mini\"");   // stale posteriors still routing
            }
        }

        // Still zero decide calls, learning visibly stalled: failures counted, age gauge alive.
        wm.verify(0, postRequestedFor(urlPathEqualTo("/policy/decide")));
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(
                meters.get("gateway.bandit.params.fetch.failures").counter().count())
                .isGreaterThan(failuresBefore));
        assertThat(meters.get("gateway.bandit.params.age.seconds").gauge().value()).isGreaterThanOrEqualTo(0.0);

        // And the moment the learner comes back, polling recovers without a restart.
        wm.stubFor(get(urlPathEqualTo("/policy/parameters"))
                .willReturn(okJson(PARAMETERS_DOC.replace("\"version\": 42", "\"version\": 43"))));
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(meters.get("gateway.bandit.params.version").gauge().value()).isEqualTo(43.0));
    }
}
