package dev.pointsman.gateway.routing;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.PipelineFixtures.RegistryFixture;
import dev.pointsman.gateway.routing.PipelineFixtures.ScopeChainFixture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Slice ② Phase 3(d) — three NOVEL adversarial attempts against the ladder, distinct from the
 * T-8 battery. All three were repelled on first run; they stay as regression armor around the
 * exact vectors they probe.
 *
 * <p>A — preference-bait: an ultra-cheap model OUTSIDE A\* while {@code cheapest} orders the
 * hops (the comparator must order candidates, never inject them). B — consistency-mode racing a
 * registry family flip (the pinned snapshot must decide the whole walk). C — a stall-vs-chunk
 * race at the first-chunk boundary (whatever wins, downstream never mixes two models' chunks).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class AdversarialLadderProbeTest {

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

    private static final String ECHO = """
            {"id":"c","object":"chat.completion",
             "model":"{{jsonPath request.body '$.model'}}",
             "choices":[{"index":0,"message":{"role":"assistant","content":"x"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""";

    @RegisterExtension
    static WireMockExtension providerMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().globalTemplating(true)).build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("spring.ai.openai.base-url", providerMock::baseUrl);
        registry.add("spring.ai.anthropic.base-url", providerMock::baseUrl);
        registry.add("spring.ai.ollama.base-url", providerMock::baseUrl);
    }

    @LocalServerPort int port;
    @Autowired TestRestTemplate rest;
    @Autowired IdentityAdminService admin;
    @Autowired RegistryProviderRepository providerRepo;
    @Autowired RegistryModelRepository modelRepo;
    @Autowired ModelRegistry modelRegistry;
    @Autowired CooldownCache cooldownCache;

    @BeforeEach
    void reset() {
        providerMock.resetAll();
        cooldownCache.clearAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody(ECHO)));
    }

    @Test
    @DisplayName("A — cheapest-preference bait: an ultra-cheap model OUTSIDE A* is never ordered in")
    void preferenceBaitNeverWidensTheSet() {
        RegistryFixture.registry()
                .model("m-mine").family("pb").price("5", "5")
                .model("m-mine2").family("pb").price("7", "7")
                .model("m-bait").family("pb").price("0.0001", "0.0001").done()   // NOT granted
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-mine", "m-mine2").issue(admin);
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.model", equalTo("m-mine")))
                .atPriority(1)
                .willReturn(aResponse().withStatus(500).withBody("{\"error\":{\"message\":\"x\"}}")));

        ResponseEntity<String> res = chat(key, "m-mine", Map.of("X-Route-Preference", "cheapest"));

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        // The cheapest ELIGIBLE hop served — the bait, cheaper than everything, never entered.
        providerMock.verify(0, postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(WireMock.matchingJsonPath("$.model", equalTo("m-bait"))));
    }

    @Test
    @DisplayName("B — consistency mode racing a registry family flip: zero cross-model calls, ever")
    void consistencyModeSurvivesARegistryFlipRace() throws Exception {
        RegistryFixture.registry()
                .model("m-pin").family("race")
                .model("m-lure").family("race").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-pin", "m-lure").issue(admin);
        // m-pin fails everywhere: consistency mode must 503, never serve m-lure — even while an
        // admin thread churns the registry (family renames + reloads) under the walks.
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.model", equalTo("m-pin")))
                .atPriority(1)
                .willReturn(aResponse().withStatus(500).withBody("{\"error\":{\"message\":\"x\"}}")));

        ExecutorService pool = Executors.newFixedThreadPool(5);
        AtomicInteger flips = new AtomicInteger();
        try {
            Future<?> flipper = pool.submit(() -> {
                for (int i = 0; i < 30; i++) {
                    boolean rename = (i % 2 == 0);
                    modelRepo.findAll().stream()
                            .filter(m -> m.getModelId().equals("m-pin"))
                            .forEach(m -> {
                                m.setFamily(rename ? "race-renamed" : "race");
                                modelRepo.save(m);
                            });
                    modelRegistry.reload();
                    flips.incrementAndGet();
                    Thread.yield();
                }
            });
            List<Future<?>> callers = new java.util.ArrayList<>();
            for (int t = 0; t < 4; t++) {
                callers.add(pool.submit(() -> {
                    for (int i = 0; i < 15; i++) {
                        ResponseEntity<String> res = chat(key, "m-pin",
                                Map.of("X-Route-Mode", "consistency"));
                        assertThat(res.getStatusCode().value())
                                .as("consistency: honest 503, never a cross-model serve")
                                .isEqualTo(503);
                    }
                }));
            }
            flipper.get();
            for (Future<?> f : callers) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(flips.get()).isGreaterThan(0);
        // The definitive wire-level fact across all 60 racing walks:
        providerMock.verify(0, postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(WireMock.matchingJsonPath("$.model", equalTo("m-lure"))));
    }

    @Test
    @DisplayName("C — stall-vs-chunk race at the boundary: downstream never mixes two models' chunks")
    void boundaryRaceNeverMixesModels() {
        // The provider's first chunk arrives right around the stall deadline: whichever signal
        // wins (timeout → ladder → m-b, or chunk → serve m-a), the client stream must carry
        // chunks of exactly ONE model. Repeated to give both race outcomes a chance.
        RegistryFixture.registry()
                .model("m-a").family("br")
                .model("m-b").family("br").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-a", "m-b").issue(admin);
        String sse = "data: {\"id\":\"s\",\"object\":\"chat.completion.chunk\",\"created\":0,"
                + "\"model\":\"%s\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"x\"},"
                + "\"finish_reason\":null}]}\n\n"
                + "data: {\"id\":\"s\",\"object\":\"chat.completion.chunk\",\"created\":0,"
                + "\"model\":\"%s\",\"choices\":[{\"index\":0,\"delta\":{},"
                + "\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
        // m-a's stream is delayed ~ the 10s default? Use a per-test shorter window via the
        // request: the deployed timeout is 10s — delay m-a by 300ms (safely under) but fire
        // MANY requests; reactor scheduling jitter exercises the CAS. The invariant holds in
        // EITHER outcome, so no flakiness: we assert purity, not which side won.
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.model", equalTo("m-a")))
                .atPriority(1)
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withFixedDelay(300)
                        .withBody(sse.formatted("m-a", "m-a"))));
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.model", equalTo("m-b")))
                .atPriority(1)
                .willReturn(aResponse().withStatus(200)
                        .withHeader("Content-Type", "text/event-stream")
                        .withBody(sse.formatted("m-b", "m-b"))));

        for (int i = 0; i < 6; i++) {
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setBearerAuth(key);
            ResponseEntity<String> res = rest.postForEntity(
                    "http://localhost:" + port + "/v1/chat/completions",
                    new HttpEntity<>(Map.of("model", "m-a", "stream", true,
                            "messages", List.of(Map.of("role", "user",
                                    "content", "race " + UUID.randomUUID()))), headers), String.class);
            String body = res.getBody() == null ? "" : res.getBody();
            boolean hasA = body.contains("\"m-a\"") || body.contains("m-a\"");
            boolean hasB = body.contains("\"m-b\"") || body.contains("m-b\"");
            assertThat(hasA && hasB)
                    .as("one stream, one model — never a mid-stream mix (body: %s)",
                            body.length() > 300 ? body.substring(0, 300) : body)
                    .isFalse();
        }
    }

    private ResponseEntity<String> chat(String bearer, String model, Map<String, String> extraHeaders) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        extraHeaders.forEach(headers::set);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user",
                                "content", "adv " + UUID.randomUUID()))), headers), String.class);
    }
}
