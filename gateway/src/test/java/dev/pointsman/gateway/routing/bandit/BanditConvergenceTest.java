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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * The convergence regression the demo fixture exists to be (the permanent-fixture ruling): with
 * known-good and known-bad arms, the gateway's whole learning loop - decide in-process, serve,
 * compose the reward, report it, poll the republished posteriors, sample from them - must
 * SEPARATE the arms in the direction their profiles dictate. Arm profiles come from the ONE
 * canonical {@code scripts/demo/arms.json}; if that file moves, this test fails loudly with the
 * path rather than drifting against a stale copy.
 *
 * <p><b>The honest boundary:</b> the Python learner's own math is tested by the policy-service
 * suite and the chi-squared sampler-parity gate. THIS test replaces it with a faithful in-test
 * Beta learner (alpha += r, beta += 1-r, republished with a bumped version), because what it
 * pins is the GATEWAY'S half of the loop - the half nothing else exercises end to end.
 *
 * <p><b>Determinism posture</b> (the pre-ruled fallback): the full-context sampler is unseeded
 * (the RNG seam is a unit-level constructor), so the assertions are ORDERING with margins at
 * N=300, not values - measured 3-of-3 retry-free before the assertion was committed.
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

    // ── the in-test Beta learner (the Python learner's faithful stand-in) ────────────
    static final Map<String, double[]> BELIEFS = new ConcurrentHashMap<>();   // arm -> [alpha, beta]
    static final AtomicLong VERSION = new AtomicLong(1);
    static HttpServer learner;

    static {
        try {
            learner = HttpServer.create(new InetSocketAddress(0), 0);
            learner.createContext("/policy/parameters", ex -> {
                StringBuilder arms = new StringBuilder();
                BELIEFS.forEach((arm, ab) -> arms.append(arms.isEmpty() ? "" : ",")
                        .append("\"").append(arm).append("\":{\"alpha\":").append(ab[0])
                        .append(",\"beta\":").append(ab[1]).append("}"));
                String body = "{\"version\":" + VERSION.get() + ",\"sampler\":\"thompson\","
                        + "\"keys\":{\"" + samplingKey() + "\":{\"arms\":{" + arms + "}}}}";
                respond(ex, 200, body);
            });
            learner.createContext("/policy/reward", ex -> {
                JsonNode r = new ObjectMapper().readTree(ex.getRequestBody());
                String arm = r.path("arm").asText();
                double reward = r.path("reward").asDouble();
                if (!arm.isBlank()) {
                    BELIEFS.compute(arm, (k, ab) -> {
                        double[] cur = ab == null ? new double[]{1.0, 1.0} : ab;
                        return new double[]{cur[0] + reward, cur[1] + (1.0 - reward)};
                    });
                    VERSION.incrementAndGet();
                }
                respond(ex, 200, "{\"accepted\":true}");
            });
            learner.createContext("/health", ex -> respond(ex, 200, "{\"status\":\"ok\"}"));
            learner.start();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String orgId;   // set once the org exists; the learner publishes under it

    private static String samplingKey() {
        return (orgId == null ? "_anon" : orgId) + ":chat";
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
        BELIEFS.clear();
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
            if (decisionId != null && !decisionId.isBlank()) {
                // The status is deliberately unchecked, and that is LOAD-BEARING TWICE: if
                // feedback were silently failing, arm-a and arm-c would both score 1.0 on
                // latency and the meanB > meanC assertion below could not pass - the ordering
                // assertions are self-checking on the feedback path working. Do not "fix" this
                // by asserting the status (that would mask nothing) and do not weaken b-vs-c
                // (that would un-check the feedback path).
                rest.exchange(url("/v1/feedback"), org.springframework.http.HttpMethod.POST,
                        new HttpEntity<>("{\"decision_id\":\"" + decisionId + "\",\"rating\":" + rating + "}",
                                keyed), String.class);
            }
        }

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

        // Read the verdict from the product's own belief surface, like the demo does.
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

    /** Events folded into this posterior: every update adds exactly 1.0 across alpha+beta,
     *  so the count is the total minus the Beta(1,1) prior. */
    private static double observations(double[] ab) {
        return (ab[0] + ab[1]) - 2.0;
    }

    private static double variance(double[] ab) {
        double a = ab[0], b = ab[1];
        return (a * b) / ((a + b) * (a + b) * (a + b + 1));
    }
}
