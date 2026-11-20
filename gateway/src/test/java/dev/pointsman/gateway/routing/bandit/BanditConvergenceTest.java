package dev.pointsman.gateway.routing.bandit;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.sun.net.httpserver.HttpServer;
import dev.pointsman.gateway.tenancy.AdminAccount;
import dev.pointsman.gateway.tenancy.AdminAccountRepository;
import dev.pointsman.gateway.tenancy.Role;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.HashMap;
import java.util.List;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.time.Duration;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;

/**
 * The convergence regression the demo fixture exists to be (the permanent-fixture ruling): with
 * known-good and known-bad arms, the gateway's whole learning loop - decide in-process, serve,
 * compose the reward, report it, poll the republished posteriors, sample from them - must
 * SEPARATE the arms in the direction their profiles dictate. Arm profiles come from the ONE
 * canonical {@code scripts/demo/arms.json}; if that file moves, this test fails loudly with the
 * path rather than drifting against a stale copy.
 *
 * <p><b>The honest boundary:</b> the Python learner's own math is tested by the policy-service
 * suite and the chi-squared sampler-parity gate. THIS test uses a fractional Beta observer of
 * the ts2 wire contract: one unit per decision, whose target a rating revises using the captured
 * composition. It deliberately does not reproduce Python's binarisation, aging or caps. It pins
 * the GATEWAY'S half of the loop; Python learning behavior remains a separate qualification.
 *
 * <p><b>Determinism posture</b> (the pre-ruled fallback): the full-context sampler is unseeded
 * (the RNG seam is a unit-level constructor), so the assertions are ORDERING with margins at
 * N=300, not values. Historical repetition evidence predates the ts2 fixture repair.
 *
 * <p><b>M-DEMO-FEEDBACK-INVERTED</b>: inverting ARM-A's rating (the ruled mutation - inverting
 * arm-c's would make it tie with arm-a and turn ordering into a coin flip) drops the best arm
 * to the bottom and every ordering assertion reverses deterministically.
 *
 * <p>Hardening tier: ~300 sequential requests against delayed stubs is soak-shaped work
 * ({@code -Phardening}), not fast-suite work.
 */
@Tag("hardening")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pointsman.test.context-fork=bandit-convergence")
@ActiveProfiles("test")
class BanditConvergenceTest {

    // ── the canonical fixture ────────────────────────────────────────────────────────
    private static final Path ARMS_JSON = Paths.get("..", "scripts", "demo", "arms.json");
    private static final JsonNode ARMS;
    static {
        try {
            ARMS = new ObjectMapper().readTree(Files.readString(ARMS_JSON));
        } catch (IOException e) {
            throw new IllegalStateException("the demo fixture is the ONE source of arm profiles and it "
                    + "is not at " + ARMS_JSON.toAbsolutePath().normalize()
                    + " - if it moved, move this reference with it", e);
        }
    }

    // Fractional observer, not a substitute for the real learner's mathematical tests.
    static final FractionalObserver OBSERVER = new FractionalObserver();
    static final List<String> WIRE_ERRORS = java.util.Collections.synchronizedList(new ArrayList<>());
    static final AtomicLong VERSION = new AtomicLong(1);
    static HttpServer learner;
    private static volatile String orgId; // published to the HTTP fixture after organization creation

    static {
        try {
            learner = HttpServer.create(new InetSocketAddress(0), 0);
            learner.createContext("/policy/parameters", ex -> {
                StringBuilder arms = new StringBuilder();
                OBSERVER.beliefs().forEach((arm, ab) -> arms.append(arms.isEmpty() ? "" : ",")
                        .append("\"").append(arm).append("\":{\"alpha\":").append(ab[0])
                        .append(",\"beta\":").append(ab[1]).append("}"));
                String body = "{\"version\":" + VERSION.get() + ",\"sampler\":\"thompson\","
                        + "\"keys\":{\"" + samplingKey() + "\":{\"arms\":{" + arms + "}}}}";
                respond(ex, 200, body);
            });
            learner.createContext("/policy/reward", ex -> {
                try {
                    JsonNode r = new ObjectMapper().readTree(ex.getRequestBody());
                    assertThat(r.path("tenant").asText()).isEqualTo(orgId);
                    assertThat(r.path("task_type").asText()).isEqualTo("chat");
                    OBSERVER.accept(r);
                    VERSION.incrementAndGet();
                    respond(ex, 200, "{\"accepted\":true}");
                } catch (AssertionError | RuntimeException error) {
                    WIRE_ERRORS.add(error.toString());
                    respond(ex, 400, "{\"accepted\":false}");
                }
            });
            learner.createContext("/health", ex -> respond(ex, 200, "{\"status\":\"ok\"}"));
            learner.start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String samplingKey() {
        return SamplingKey.compose(orgId == null ? "_anon" : orgId, "chat", RewardComposition.ADDITIVE);
    }

    /** Only the additive completion/feedback subset used by this fixture is accepted. */
    private static final class FractionalObserver {
        private final Map<String, JsonNode> completions = new HashMap<>();
        private final Map<String, JsonNode> ratings = new HashMap<>();

        synchronized void clear() { completions.clear(); ratings.clear(); }
        synchronized int completionCount() { return completions.size(); }
        synchronized int feedbackCount() { return ratings.size(); }

        synchronized void accept(JsonNode event) {
            assertThat(event.path("learning_semantics").asText()).isEqualTo("ts2");
            assertThat(event.path("weight").asDouble()).isEqualTo(1.0);
            String id = event.path("decision_id").asText();
            assertThat(id).isNotBlank();
            assertThat(event.path("arm").asText()).isNotBlank();
            switch (event.path("signal_kind").asText()) {
                case "completion" -> {
                    assertThat(compose(event.path("reward_context"), null))
                            .isCloseTo(event.path("reward").asDouble(), within(1e-9));
                    JsonNode prior = completions.putIfAbsent(id, event.deepCopy());
                    if (prior != null) { assertThat(event).isEqualTo(prior); }
                }
                case "feedback" -> {
                    assertThat(event.path("latency_ms").isNull()).isTrue();
                    assertThat(event.path("cost_usd").isNull()).isTrue();
                    assertThat(event.path("quality_score").isNumber()).isTrue();
                    JsonNode prior = ratings.get(id);
                    long revision = event.path("revision").asLong();
                    if (prior == null || revision > prior.path("revision").asLong()) {
                        ratings.put(id, event.deepCopy());
                    } else if (revision == prior.path("revision").asLong()) {
                        assertThat(event).isEqualTo(prior);
                    }
                }
                default -> throw new AssertionError("unexpected signal kind: " + event);
            }
        }

        synchronized Map<String, double[]> beliefs() {
            Map<String, double[]> result = new HashMap<>();
            completions.forEach((id, completion) -> {
                JsonNode rating = ratings.get(id);
                if (rating != null) {
                    assertThat(rating.path("arm")).isEqualTo(completion.path("arm"));
                }
                Double explicit = rating == null || rating.path("retract").asBoolean()
                        ? null : rating.path("quality_score").asDouble();
                double target = compose(completion.path("reward_context"), explicit);
                double[] ab = result.computeIfAbsent(completion.path("arm").asText(), k -> new double[]{1, 1});
                ab[0] += target;
                ab[1] += 1.0 - target;
            });
            return result;
        }
    }

    private static double compose(JsonNode context, Double explicit) {
        assertThat(context.path("composition").asText()).isEqualTo("additive");
        Map<String, Double> components = new HashMap<>();
        context.path("components").fields().forEachRemaining(e -> components.put(e.getKey(), e.getValue().asDouble()));
        if (explicit != null) { components.put("explicit", explicit); }
        double quality = 0, qualityWeight = 0, consumption = 0, consumptionWeight = 0;
        for (var e : components.entrySet()) {
            double weight = context.path("weights").path(e.getKey()).asDouble();
            if (Set.of("latency", "cost", "length").contains(e.getKey())) {
                consumption += weight * e.getValue();
                consumptionWeight += weight;
            } else {
                quality += weight * e.getValue();
                qualityWeight += weight;
            }
        }
        if (qualityWeight > 0 && consumptionWeight > 0) {
            double preference = context.path("quality_preference").asDouble();
            return preference * quality / qualityWeight + (1.0 - preference) * consumption / consumptionWeight;
        }
        return qualityWeight > 0 ? quality / qualityWeight
                : consumptionWeight > 0 ? consumption / consumptionWeight : 0.5;
    }

    private static void verifyObserverContract() throws IOException {
        JsonNode fixture = new ObjectMapper().readTree(Files.readString(
                Path.of("src/test/resources/bandit/ts2_context_parity.json")));
        int checked = 0;
        for (JsonNode c : fixture.path("cases")) {
            JsonNode context = c.path("context");
            if (!context.path("composition").asText().equals("additive")) { continue; }
            assertThat(compose(context, null)).isCloseTo(c.path("reward").asDouble(), within(1e-9));
            for (double score : new double[]{0, 0.5, 1}) {
                assertThat(compose(context, score)).isCloseTo(c.path("rated").path(String.valueOf(score)).asDouble(), within(1e-9));
            }
            checked++;
        }
        assertThat(checked).isGreaterThan(300);
        JsonNode completion = fixture.path("requests").get(0).deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) completion.path("reward_context"))
                .put("quality_preference", 0.6);
        var feedback = completion.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) feedback).put("signal_kind", "feedback")
                .put("revision", 1).put("quality_score", 0.0).putNull("latency_ms").putNull("cost_usd");
        FractionalObserver observer = new FractionalObserver();
        observer.accept(feedback); // late-arriving completion must still acquire its earlier rating
        assertThat(observer.beliefs()).isEmpty();
        observer.accept(completion);
        observer.accept(completion); // delivery retries are not independent observations
        observer.accept(feedback);
        String arm = completion.path("arm").asText();
        assertThat(observations(observer.beliefs().get(arm))).isCloseTo(1.0, within(1e-9));
        assertThat(observer.beliefs().get(arm)[0]).isCloseTo(1 + compose(completion.path("reward_context"), 0.0), within(1e-9));
        var revision = feedback.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) revision).put("revision", 2).put("quality_score", 1.0);
        observer.accept(revision);
        observer.accept(feedback); // older delivery cannot undo the correction
        assertThat(observations(observer.beliefs().get(arm))).isCloseTo(1.0, within(1e-9));
        assertThat(observer.beliefs().get(arm)[0]).isCloseTo(1 + compose(completion.path("reward_context"), 1.0), within(1e-9));
        assertThat(compose(completion.path("reward_context"), 1.0) - compose(completion.path("reward_context"), 0.0))
                .isCloseTo(0.6, within(1e-9));
        System.out.printf("[convergence] observer controls: %d additive contexts, revision/order/retry mass checks passed%n", checked);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange ex, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    @AfterAll
    static void stopLearner() {
        learner.stop(0);
    }

    // ── the three arms as one provider dialect, per the fixture's profiles ──────────
    @RegisterExtension
    static WireMockExtension providers = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort()).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("pointsman.bandit.enabled", () -> "true");
        registry.add("pointsman.bandit.policy-service-url", () -> "http://localhost:" + learner.getAddress().getPort());
        registry.add("pointsman.bandit.params-poll-ms", () -> "150");
        registry.add("pointsman.bandit.feedback-rpm-limit", () -> "100000");
        // The fixture's tuned latency target, for the fixture's declared reason: at the 2000ms
        // default a 120ms arm and a 500ms arm both clamp to a perfect latency score.
        registry.add("pointsman.bandit.reward.latency-target-ms",
                () -> ARMS.path("tuned_knobs").path("POINTSMAN_BANDIT_REWARD_LATENCY_TARGET_MS").path("demo").asText());
        // The fixture's exploration floor too: at the product default a clear winner starves
        // the losers to ~1 pull per 300 requests, and an arm with one observation is noise, not a
        // measurement. The fixture is the ONE source of the demo's tuned knobs - the test reads
        // every one of them, or it is testing a different configuration than the demo ships.
        registry.add("pointsman.bandit.exploration.floor",
                () -> ARMS.path("tuned_knobs").path("POINTSMAN_BANDIT_EXPLORATION_FLOOR").path("demo").asText());
        // The demo promises correctness over speed, so it declares this trade-off rather than
        // mistaking the cost-leaning product default for a correctness guarantee.
        registry.add("pointsman.bandit.reward.quality-preference",
                () -> ARMS.path("tuned_knobs").path("POINTSMAN_BANDIT_REWARD_QUALITY_PREFERENCE").path("demo").asText());
        registry.add("spring.ai.openai.base-url", providers::baseUrl);
        // One routing group, three candidates, all on the openai dialect (three native dialects
        // would triple the stub grammar and prove nothing extra about the LOOP).
        registry.add("pointsman.routing.groups.demo-learning.strategy", () -> "bandit");
        for (int i = 0; i < ARMS.path("arms").size(); i++) {
            String model = ARMS.path("arms").get(i).path("model").asText();
            int idx = i;
            registry.add("pointsman.routing.groups.demo-learning.candidates[" + idx + "].provider", () -> "openai");
            registry.add("pointsman.routing.groups.demo-learning.candidates[" + idx + "].model", () -> model);
            registry.add("pointsman.routing.groups.demo-learning.candidates[" + idx + "].weight", () -> "1");
        }
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired AdminAccountRepository accounts;
    @Autowired PasswordEncoder passwordEncoder;
    private String demoKey;

    @BeforeEach
    void seed() {
        // Static state cleared per method: fine with one test, a trap the moment a second arrives.
        OBSERVER.clear();
        WIRE_ERRORS.clear();
        VERSION.set(1);
        orgId = null;
        for (JsonNode arm : ARMS.path("arms")) {
            String model = arm.path("model").asText();
            String answer = arm.path("answer").asText();
            int delay = arm.path("delay_ms").asInt();
            providers.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                    .withRequestBody(matchingJsonPath("$.model", com.github.tomakehurst.wiremock.client.WireMock.equalTo(model)))
                    .willReturn(aResponse().withStatus(200)
                            .withHeader("Content-Type", "application/json")
                            .withFixedDelay(delay)
                            .withBody("{\"id\":\"c1\",\"object\":\"chat.completion\",\"model\":\"" + model + "\","
                                    + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\""
                                    + answer + "\"},\"finish_reason\":\"stop\"}],"
                                    + "\"usage\":{\"prompt_tokens\":18,\"completion_tokens\":2,\"total_tokens\":20}}")));
        }
        accounts.deleteAll();
        accounts.save(new AdminAccount("admin", passwordEncoder.encode("pw"), Role.ADMIN));
        for (JsonNode arm : ARMS.path("arms")) {
            registerModel(arm.path("model").asText());
        }
        Map org = rest.withBasicAuth("admin", "pw").postForEntity(
                url("/admin/organizations"), json(Map.of("name", "convergence-org")), Map.class).getBody();
        orgId = String.valueOf(org.get("id"));
        Map key = rest.withBasicAuth("admin", "pw").postForEntity(
                url("/admin/organizations/" + orgId + "/keys"),
                json(Map.of("label", "convergence", "kind", "service")), Map.class).getBody();
        demoKey = String.valueOf(key.get("key"));
    }

    /** Model rows through the same door the demo script uses - the registry admin API. */
    private void registerModel(String model) {
        ResponseEntity<Map> resp = rest.withBasicAuth("admin", "pw").postForEntity(
                url("/admin/registry/models"),
                json(Map.of("provider_name", "openai", "model_id", model,
                        "input_per1k", 0.001, "output_per1k", 0.001, "enabled", true)), Map.class);
        // 409/400 on re-run (row already exists from a previous method) is fine - the row is there.
        if (!resp.getStatusCode().is2xxSuccessful() && resp.getStatusCode().value() != 409
                && resp.getStatusCode().value() != 400) {
            throw new AssertionError("model row for " + model + " not creatable: " + resp);
        }
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private HttpEntity<String> json(Map<String, ?> body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        try {
            return new HttpEntity<>(new ObjectMapper().writeValueAsString(body), headers);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("the loop converges: known-good and known-bad arms separate in the profiles' own order")
    void armsSeparateInTheFixturesOrder() throws Exception {
        verifyObserverContract();
        String question = ARMS.path("question").asText();
        String expected = ARMS.path("expected_answer").asText();
        int n = 300;

        HttpHeaders keyed = new HttpHeaders();
        keyed.setContentType(MediaType.APPLICATION_JSON);
        keyed.setBearerAuth(demoKey);

        for (int i = 0; i < n; i++) {
            ResponseEntity<String> resp = rest.exchange(url("/v1/chat/completions"),
                    org.springframework.http.HttpMethod.POST,
                    new HttpEntity<>("{\"model\":\"demo-learning\",\"messages\":[{\"role\":\"user\","
                            + "\"content\":\"" + question + " #" + i + "\"}]}", keyed), String.class);
            assertThat(resp.getStatusCode().value()).isEqualTo(200);
            String answer = new ObjectMapper().readTree(resp.getBody())
                    .path("choices").get(0).path("message").path("content").asText();
            int rating = rating(answer, expected);

            // STRUCTURAL correlation: this response's own X-Decision-Id - never the newest row
            // of the async decision feed, which is a silent race (the log only ever offers to a
            // bounded queue; a lost race lands this rating on the PREVIOUS request's arm).
            String decisionId = resp.getHeaders().getFirst("X-Decision-Id");
            assertThat(decisionId).isNotBlank();
            ResponseEntity<String> feedback = rest.exchange(url("/v1/feedback"), org.springframework.http.HttpMethod.POST,
                        new HttpEntity<>("{\"decision_id\":\"" + decisionId + "\",\"rating\":" + rating + "}",
                                keyed), String.class);
            assertThat(feedback.getStatusCode().is2xxSuccessful()).isTrue();
        }
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            assertThat(WIRE_ERRORS).isEmpty();
            assertThat(OBSERVER.completionCount()).isEqualTo(n);
            assertThat(OBSERVER.feedbackCount()).isEqualTo(n);
        });
        assertThat(OBSERVER.beliefs().values().stream().mapToDouble(BanditConvergenceTest::observations).sum())
                .as("one unit per decision; feedback revises the target rather than adding evidence")
                .isCloseTo(n, within(1e-6));

        // The demo's headline is that provenance SHIFTS to posterior - so the regression
        // asserts it. This also gives the sampling-key coupling a legible failure: if the
        // classifier's task type ever stops matching the published key, every decision falls
        // back to uniform_prior and THIS fails by name, not as "arms didn't separate".
        JsonNode recent = new ObjectMapper().readTree(rest.withBasicAuth("admin", "pw")
                .getForEntity(url("/admin/ops/decisions?size=50"), String.class).getBody());
        long posterior = 0, total = 0;
        for (JsonNode d : recent.path("items")) {
            total++;
            if ("posterior".equals(d.path("provenance").asText())) {
                posterior++;
            }
        }
        assertThat(total).isGreaterThan(0);
        assertThat((double) posterior / total)
                .as("by the end of the run, decisions are predominantly posterior-sampled "
                        + "(%d of %d) - if this fails while the means are flat, suspect the "
                        + "sampling key (published '%s' vs the classifier's task type)",
                        posterior, total, samplingKey())
                .isGreaterThan(0.7);

        // Wait for the final published snapshot, then read the product's own belief surface.
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            JsonNode polled = new ObjectMapper().readTree(rest.withBasicAuth("admin", "pw")
                    .getForEntity(url("/admin/bandit/state"), String.class).getBody());
            double mass = 0;
            for (String arm : new String[]{"demo-arm-a", "demo-arm-b", "demo-arm-c"}) {
                double[] actual = betaOf(polled, arm);
                double[] expectedBelief = OBSERVER.beliefs().get("openai:" + arm);
                assertThat(actual[0]).isCloseTo(expectedBelief[0], within(1e-6));
                assertThat(actual[1]).isCloseTo(expectedBelief[1], within(1e-6));
                mass += observations(actual);
            }
            assertThat(mass).isCloseTo(n, within(1e-6));
        });
        JsonNode state = new ObjectMapper().readTree(rest.withBasicAuth("admin", "pw")
                .getForEntity(url("/admin/bandit/state"), String.class).getBody());
        double meanA = meanOf(state, "demo-arm-a");
        double meanB = meanOf(state, "demo-arm-b");
        double meanC = meanOf(state, "demo-arm-c");
        // The observed state, printed ALWAYS - not only on failure. This exists because a run
        // once showed arm-c at 0.33 (the intended composite, to two decimals) computed from a
        // SINGLE pull whose cold-start latency happened to zero the latency term: a number that
        // was right for the wrong reason, and would have certified a reward-semantics change it
        // never exercised. Pull counts beside the means are what made that legible.
        for (String arm : new String[]{"demo-arm-a", "demo-arm-b", "demo-arm-c"}) {
            double[] ab = betaOf(state, arm);
            System.out.printf("[convergence] %s alpha=%.2f beta=%.2f mean=%.4f observations=%.0f%n",
                    arm, ab[0], ab[1], ab[0] / (ab[0] + ab[1]), observations(ab));
        }

        // A mean is only evidence if something was observed, so the SAMPLE is asserted before any
        // mean is. What this IS: a backstop against collapse-to-noise - the case that actually
        // occurred, an arm at one pull whose mean read 0.33 and looked like the intended composite.
        // What this is NOT, measured rather than assumed: a detector for an exploration-floor
        // regression. Dropping the floor to the 0.01 product default left arm-c with 2 observations
        // in one run and 12 in the next, while the fixture's 0.15 gave 22 - the distributions
        // overlap at N=300, so no threshold here separates the two configurations without either
        // missing regressions or flaking. The floor is asserted where it can be: as configuration,
        // read from the fixture above.
        for (String arm : new String[]{"demo-arm-b", "demo-arm-c"}) {
            assertThat(observations(betaOf(state, arm)))
                    .as("%s must be pulled enough for its posterior to mean anything - a mean from "
                            + "one pull is noise wearing a number", arm)
                    .isGreaterThanOrEqualTo(10.0);
        }

        assertThat(meanA).as("fast/good above slow/good (latency separates them; a=%s b=%s c=%s)",
                meanA, meanB, meanC).isGreaterThan(meanB + 0.03);
        assertThat(meanB).as("slow/good above fast/poor (feedback separates them)")
                .isGreaterThan(meanC + 0.03);

        double[] a = betaOf(state, "demo-arm-a");
        double[] c = betaOf(state, "demo-arm-c");
        double sigma = Math.sqrt(variance(a) + variance(c));
        assertThat((meanA - meanC) / sigma)
                .as("best vs worst by the belief surface's own >=2-sigma convergence rule")
                .isGreaterThanOrEqualTo(2.0);
    }

    /** The scorer - M-DEMO-FEEDBACK-INVERTED flips ARM-A's rating here and ordering reverses. */
    private static int rating(String answer, String expected) {
        return answer.replaceAll("\\D", "").equals(expected) ? 1 : -1;
    }

    private static double meanOf(JsonNode state, String arm) {
        double[] ab = betaOf(state, arm);
        return ab[0] / (ab[0] + ab[1]);
    }

    private static double[] betaOf(JsonNode state, String arm) {
        for (JsonNode w : state.path("workloads")) {
            for (JsonNode a : w.path("arms")) {
                if (a.path("arm").asText().contains(arm)) {
                    return new double[]{a.path("alpha").asDouble(), a.path("beta").asDouble()};
                }
            }
        }
        throw new AssertionError("arm " + arm + " never appeared on the belief surface: " + state);
    }

    /** Decisions folded into this fractional observer: each contributes 1.0 across alpha+beta,
     *  so the count is the total minus the Beta(1,1) prior. */
    private static double observations(double[] ab) {
        return (ab[0] + ab[1]) - 2.0;
    }

    private static double variance(double[] ab) {
        double a = ab[0], b = ab[1];
        return (a * b) / ((a + b) * (a + b) * (a + b + 1));
    }
}
