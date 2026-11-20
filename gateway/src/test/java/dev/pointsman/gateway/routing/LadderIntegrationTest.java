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

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * T-8 — the fallback ladder end-to-end (REQ-S9-01..04, REQ-S9-06, decision-table rows 10/11/13
 * — the T-1/T-6 deferral CLOSES here). Every scenario body-verifies the upstream (a 200 alone
 * proves nothing): per-model failure stubs select on {@code $.model}, so "which model failed and
 * which served" is wire-level fact, not response-shape inference.
 *
 * <p>Ladder-rung ordering is proven by CONSTRUCTION per scenario: each fixture offers exactly
 * one candidate per rung and kills rungs progressively; the served id names the rung that fired.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // Two DEPLOYMENTS of the same model (rung 1): openai + anthropic arms.
        "pointsman.routing.groups.m-dual.strategy=priority",
        "pointsman.routing.groups.m-dual.candidates[0].provider=openai",
        "pointsman.routing.groups.m-dual.candidates[0].model=m-dual",
        "pointsman.routing.groups.m-dual.candidates[0].weight=2",
        "pointsman.routing.groups.m-dual.candidates[1].provider=anthropic",
        "pointsman.routing.groups.m-dual.candidates[1].model=m-dual",
        "pointsman.routing.groups.m-dual.candidates[1].weight=1",
        // The tier chain for rungs 4/5: economy → (up) → balanced → (up) → frontier;
        // downgrade-to edges give the reverse direction.
        "pointsman.routing.groups.frontier.strategy=priority",
        "pointsman.routing.groups.frontier.candidates[0].provider=openai",
        "pointsman.routing.groups.frontier.candidates[0].model=m-frontier",
        "pointsman.routing.groups.frontier.candidates[0].weight=1",
        "pointsman.routing.groups.frontier.downgrade-to=balanced",
        "pointsman.routing.groups.balanced.strategy=priority",
        "pointsman.routing.groups.balanced.candidates[0].provider=openai",
        "pointsman.routing.groups.balanced.candidates[0].model=m-balanced",
        "pointsman.routing.groups.balanced.candidates[0].weight=1",
        "pointsman.routing.groups.balanced.downgrade-to=economy",
        "pointsman.routing.groups.economy.strategy=priority",
        "pointsman.routing.groups.economy.candidates[0].provider=openai",
        "pointsman.routing.groups.economy.candidates[0].model=m-economy",
        "pointsman.routing.groups.economy.candidates[0].weight=1",
})
@ActiveProfiles("test")
class LadderIntegrationTest {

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
    @Autowired io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry circuitBreakers;
    @Autowired CooldownCache cooldownCache;

    @BeforeEach
    void reset() {
        providerMock.resetAll();
        circuitBreakers.getAllCircuitBreakers().forEach(
                io.github.resilience4j.circuitbreaker.CircuitBreaker::reset);
        cooldownCache.clearAll();
        // Default: everything succeeds with the echo (openai + anthropic wire shapes).
        stubEchoOpenAi();
        providerMock.stubFor(post(urlPathEqualTo("/v1/messages")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json")
                .withBody("""
                        {"id":"m","type":"message","role":"assistant","model":"m-dual",
                         "content":[{"type":"text","text":"x"}],
                         "stop_reason":"end_turn","usage":{"input_tokens":1,"output_tokens":1}}""")));
    }

    private void stubEchoOpenAi() {
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody(ECHO)));
    }

    /** A priority-2 failure stub for ONE model id on the openai wire (body-matched). */
    private void failModel(String model, int status, String body) {
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.model", equalTo(model)))
                .atPriority(1)
                .willReturn(aResponse().withStatus(status)
                        .withHeader("Content-Type", "application/json").withBody(body)));
    }

    // ── Rung ordering, proven per rung ─────────────────────────────────────────

    @Test
    @DisplayName("rung 1 — primary deployment killed → the same model's OTHER deployment serves FIRST (not a sibling)")
    void sameModelOtherDeploymentServesBeforeAnySibling() {
        RegistryFixture.registry()
                .model("m-dual").family("dual-fam")
                .model("m-sibling").family("dual-fam").done()   // same family — must NOT be preferred
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-dual", "m-sibling").issue(admin);
        // openai (primary arm) 500s for m-dual; anthropic serves it.
        failModel("m-dual", 500, "{\"error\":{\"message\":\"boom\"}}");

        ResponseEntity<String> res = chat(key, "m-dual", Map.of());

        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);
        // The anthropic wire carried m-dual — rung 1, same model.
        providerMock.verify(1, postRequestedFor(urlPathEqualTo("/v1/messages"))
                .withRequestBody(matchingJsonPath("$.model", equalTo("m-dual"))));
        // The family sibling was never touched.
        assertUpstreamNever("m-sibling");
        assertThat(res.getHeaders().getFirst("X-Attempted-Models")).contains("m-dual");
        assertThat(res.getHeaders().getFirst("X-Served-Provider")).isEqualTo("anthropic");
    }

    @Test
    @DisplayName("rung 2 before rung 3 — family sibling serves before a mere tier-mate")
    void familyBeforeTier() {
        RegistryFixture.registry()
                .model("m-a").family("fam-x").tier("mid")
                .model("m-a-kin").family("fam-x").tier("mid")
                .model("m-stranger").tier("mid").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-a", "m-a-kin", "m-stranger").issue(admin);
        failModel("m-a", 500, "{\"error\":{\"message\":\"down\"}}");

        ResponseEntity<String> res = chat(key, "m-a", Map.of());

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(bodyModel(res)).isEqualTo("m-a-kin");           // family (rung 2)
        assertUpstreamNever("m-stranger");                         // tier-mate (rung 3) not needed
        assertThat(res.getHeaders().getFirst("X-Model-Resolution"))
                .contains("fallback(m-a -> m-a-kin, rung 2,").contains("upstream_error");
    }

    @Test
    @DisplayName("rung 3 — no family → the tier-mate serves")
    void tierMateAfterFamilyExhausted() {
        RegistryFixture.registry()
                .model("m-a").tier("mid")
                .model("m-stranger").tier("mid").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-a", "m-stranger").issue(admin);
        failModel("m-a", 500, "{\"error\":{\"message\":\"down\"}}");

        ResponseEntity<String> res = chat(key, "m-a", Map.of());

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(bodyModel(res)).isEqualTo("m-stranger");
        assertThat(res.getHeaders().getFirst("X-Model-Resolution")).contains("rung 3");
    }

    @Test
    @DisplayName("rung 4 before rung 5 — tier UP (quality-preserving) before tier DOWN (kill progressively)")
    void tierUpBeforeTierDown() {
        RegistryFixture.registry()
                .model("m-balanced").tier("balanced")
                .model("m-frontier").tier("frontier")
                .model("m-economy").tier("economy").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain()
                .key("m-balanced", "m-frontier", "m-economy").issue(admin);
        failModel("m-balanced", 500, "{\"error\":{\"message\":\"down\"}}");

        // Both neighbors healthy → UP (frontier) must win over DOWN (economy).
        ResponseEntity<String> res = chat(key, "m-balanced", Map.of());
        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(bodyModel(res)).as("tier-up wins when available").isEqualTo("m-frontier");
        assertUpstreamNever("m-economy");
        assertThat(res.getHeaders().getFirst("X-Model-Resolution")).contains("rung 4");

        // Progressive kill: frontier down too → rung 5 serves economy.
        providerMock.resetAll();
        stubEchoOpenAi();
        cooldownCache.clearAll();
        circuitBreakers.getAllCircuitBreakers().forEach(
                io.github.resilience4j.circuitbreaker.CircuitBreaker::reset);
        failModel("m-balanced", 500, "{\"error\":{\"message\":\"down\"}}");
        failModel("m-frontier", 500, "{\"error\":{\"message\":\"down too\"}}");

        ResponseEntity<String> res2 = chat(key, "m-balanced", Map.of());
        assertThat(res2.getStatusCode().value()).isEqualTo(200);
        assertThat(bodyModel(res2)).as("tier-down is the last resort").isEqualTo("m-economy");
        assertThat(res2.getHeaders().getFirst("X-Model-Resolution")).contains("rung 5");
        assertThat(res2.getHeaders().getFirst("X-Attempted-Models"))
                .contains("m-balanced").contains("m-frontier").contains("m-economy");
    }

    // ── Error-typed chains (REQ-S9-04) ─────────────────────────────────────────

    @Test
    @DisplayName("row 13 — capability_mismatch from the provider → typed failover + drift on the CLAIM")
    void capabilityMismatchFailsOverAndEmitsDrift(
            @Autowired io.micrometer.core.instrument.MeterRegistry meters) {
        RegistryFixture.registry()
                .model("m-claims").family("f").vision(true)     // registry CLAIMS vision
                .model("m-truth").family("f").vision(true).done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-claims", "m-truth").issue(admin);
        failModel("m-claims", 400,
                "{\"error\":{\"message\":\"This model does not support image input\","
                        + "\"type\":\"invalid_request_error\"}}");
        double before = drift(meters, "capability_mismatch");

        ResponseEntity<String> res = chatWithImage(key, "m-claims");

        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);
        assertThat(bodyModel(res)).isEqualTo("m-truth");
        assertThat(drift(meters, "capability_mismatch"))
                .as("registry-suspect drift on the capability claim").isGreaterThan(before);
    }

    @Test
    @DisplayName("row 11 — provider model_not_found → typed failover + drift (X-Attempted-Models disclosed)")
    void modelNotFoundFailsOverWithDrift(
            @Autowired io.micrometer.core.instrument.MeterRegistry meters) {
        RegistryFixture.registry()
                .model("m-ghost").family("g")
                .model("m-real").family("g").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-ghost", "m-real").issue(admin);
        failModel("m-ghost", 404,
                "{\"error\":{\"message\":\"The model 'm-ghost' does not exist\","
                        + "\"type\":\"invalid_request_error\",\"code\":\"model_not_found\"}}");
        double before = drift(meters, "model_not_found_upstream");

        ResponseEntity<String> res = chat(key, "m-ghost", Map.of());

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(bodyModel(res)).isEqualTo("m-real");
        assertThat(res.getHeaders().getFirst("X-Attempted-Models")).contains("m-ghost");
        assertThat(drift(meters, "model_not_found_upstream")).isGreaterThan(before);
    }

    @Test
    @DisplayName("context_length_exceeded → the STRICTLY-larger-window member, skipping rung order")
    void contextLengthHopsToLargerWindow() {
        RegistryFixture.registry()
                .model("m-small").family("cw").context(8_000)
                .model("m-slightly").family("cw").context(4_000)   // family kin but SMALLER — must skip
                .model("m-large").context(64_000).done()           // no family — but LARGER wins
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-small", "m-slightly", "m-large").issue(admin);
        failModel("m-small", 400,
                "{\"error\":{\"message\":\"maximum context length exceeded\","
                        + "\"type\":\"invalid_request_error\",\"code\":\"context_length_exceeded\"}}");

        ResponseEntity<String> res = chat(key, "m-small", Map.of());

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(bodyModel(res)).as("window-ascending chain overrides family order")
                .isEqualTo("m-large");
        assertUpstreamNever("m-slightly");
        assertThat(res.getHeaders().getFirst("X-Model-Resolution")).contains("context_length");
    }

    @Test
    @DisplayName("429 → the DEPLOYMENT cooled + advanced; the cooled deployment takes no further calls")
    void rateLimitCoolsAndAdvances() {
        RegistryFixture.registry()
                .model("m-dual").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-dual").issue(admin);
        failModel("m-dual", 429, "{\"error\":{\"message\":\"rate limit exceeded\"}}");

        ResponseEntity<String> res = chat(key, "m-dual", Map.of());

        assertThat(res.getStatusCode().value()).isEqualTo(200);   // anthropic arm (rung 1) served
        // REQ-S7-03: the cooldown is keyed by the DEPLOYMENT (provider:model), not the bare provider —
        // so a 429 on openai:m-dual cools only that deployment, never every openai model.
        assertThat(cooldownCache.isOnCooldown("openai:m-dual"))
                .as("the 429'd deployment is cooling").isTrue();
        assertThat(cooldownCache.isOnCooldown("openai"))
                .as("cooldown is no longer keyed by bare provider").isFalse();
        providerMock.verify(1, postRequestedFor(urlPathEqualTo("/v1/messages"))
                .withRequestBody(matchingJsonPath("$.model", equalTo("m-dual"))));
    }

    @Test
    @DisplayName("NonRetryableCallerError → fail fast: NO ladder, NO second call")
    void callerErrorNeverLadders() {
        RegistryFixture.registry()
                .model("m-a").family("f")
                .model("m-b").family("f").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-a", "m-b").issue(admin);
        failModel("m-a", 400,
                "{\"error\":{\"message\":\"content_policy violation: flagged\","
                        + "\"type\":\"invalid_request_error\",\"code\":\"content_filter\"}}");

        ResponseEntity<String> res = chat(key, "m-a", Map.of());

        assertThat(res.getStatusCode().is4xxClientError())
                .as("the caller's error passes through typed (body: %s)", res.getBody()).isTrue();
        // Exactly ONE upstream call ever happened — the sibling was never consulted.
        providerMock.verify(1, postRequestedFor(urlPathEqualTo("/v1/chat/completions")));
        assertUpstreamNever("m-b");
    }

    // ── Modes, budget, exhaustion (rows 10 + REQ-S9-02/03) ─────────────────────

    @Test
    @DisplayName("consistency mode — same model only: cross-model NEVER attempted, exhaustion = 503 model_unavailable")
    void consistencyModeTruncatesAfterRungOne() {
        RegistryFixture.registry()
                .model("m-dual").family("dual-fam")
                .model("m-sibling").family("dual-fam").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-dual", "m-sibling").issue(admin);
        // BOTH deployments of m-dual fail (openai body-matched + the whole anthropic wire).
        failModel("m-dual", 500, "{\"error\":{\"message\":\"down\"}}");
        providerMock.stubFor(post(urlPathEqualTo("/v1/messages")).willReturn(aResponse()
                .withStatus(500).withBody("{}")));

        ResponseEntity<String> res = chat(key, "m-dual", Map.of("X-Route-Mode", "consistency"));

        assertThat(res.getStatusCode().value()).isEqualTo(503);
        assertThat(res.getBody()).contains("model_unavailable");
        assertThat(res.getHeaders().getFirst("X-Route-Mode")).isEqualTo("consistency");
        assertUpstreamNever("m-sibling");   // the whole point: zero cross-model calls
    }

    @Test
    @DisplayName("row 10 — everything down: 503 all_allowed_models_unavailable + Retry-After + X-Attempted-Models + details")
    void exhaustionIsTheStructured503() throws Exception {
        RegistryFixture.registry()
                .model("m-a").family("f")
                .model("m-b").family("f").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-a", "m-b").issue(admin);
        providerMock.resetAll();   // EVERY wire fails
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(500).withBody("{\"error\":{\"message\":\"dead\"}}")));
        providerMock.stubFor(post(urlPathEqualTo("/v1/messages")).willReturn(aResponse()
                .withStatus(500).withBody("{}")));
        providerMock.stubFor(post(urlPathEqualTo("/api/chat")).willReturn(aResponse()
                .withStatus(500).withBody("{}")));

        ResponseEntity<String> res = chat(key, "m-a", Map.of());

        assertThat(res.getStatusCode().value()).isEqualTo(503);
        assertThat(res.getHeaders().getFirst("Retry-After")).isNotBlank();
        assertThat(res.getHeaders().getFirst("X-Attempted-Models")).contains("m-a");
        var error = new com.fasterxml.jackson.databind.ObjectMapper()
                .readTree(res.getBody()).path("error");
        assertThat(error.path("code").asText()).isEqualTo("all_allowed_models_unavailable");
        assertThat(error.path("details").path("attempted_models").isArray()).isTrue();
    }

    @Test
    @DisplayName("attempt budget — max-attempts bounds the walk even with candidates left")
    void attemptBudgetRespected() {
        // Six same-family candidates, all failing: the budget (5, counting the primary) must
        // stop the walk at exactly 5 upstream calls.
        var reg = RegistryFixture.registry();
        for (int i = 1; i <= 6; i++) {
            reg.model("m-b" + i).family("wide").done();
        }
        reg.install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain()
                .key("m-b1", "m-b2", "m-b3", "m-b4", "m-b5", "m-b6").issue(admin);
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(500).withBody("{\"error\":{\"message\":\"dead\"}}")));

        ResponseEntity<String> res = chat(key, "m-b1", Map.of());

        assertThat(res.getStatusCode().value()).isEqualTo(503);
        providerMock.verify(5, postRequestedFor(urlPathEqualTo("/v1/chat/completions")));
    }

    @Test
    @DisplayName("inv. 1 under the ladder — a family sibling OUTSIDE A* is never hopped to (503, zero calls)")
    void ladderNeverHopsOutsideTheAllowedSet() {
        RegistryFixture.registry()
                .model("m-a").family("fam-z")
                .model("m-a-kin").family("fam-z").done()     // same family — but NOT granted
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-a").issue(admin);   // kin excluded
        failModel("m-a", 500, "{\"error\":{\"message\":\"down\"}}");

        ResponseEntity<String> res = chat(key, "m-a", Map.of());

        assertThat(res.getStatusCode().value())
                .as("exhaustion, never an out-of-contract serve (body: %s)", res.getBody())
                .isEqualTo(503);
        assertUpstreamNever("m-a-kin");   // body-verified: the sibling was never consulted
    }

    @Test
    @DisplayName("REQ-S9-09 — cheapest orders by price, fastest by observed latency; both within E(r)")
    void preferenceOrdersWithinTheSet() {
        RegistryFixture.registry()
                .model("m-cheap").family("pref").price("0.001", "0.001")
                .model("m-pricey").family("pref").price("9", "9").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-cheap", "m-pricey").issue(admin);
        // Primary (m-pricey) fails → the rung-2 family hop must pick by PREFERENCE. With only
        // one alternative this proves the plumbing; the ORDERING is proven by the ladder unit
        // comparator + the smoke rig's two-alternative scenario (S20).
        failModel("m-pricey", 500, "{\"error\":{\"message\":\"down\"}}");

        ResponseEntity<String> cheapest = chat(key, "m-pricey", Map.of("X-Route-Preference", "cheapest"));
        assertThat(cheapest.getStatusCode().value()).isEqualTo(200);
        assertThat(bodyModel(cheapest)).isEqualTo("m-cheap");
        assertThat(cheapest.getHeaders().getFirst("X-Route-Preference")).isEqualTo("cheapest");

        // fastest: warm m-cheap's latency stats with a direct serve, then assert the hop again.
        assertThat(chat(key, "m-cheap", Map.of()).getStatusCode().value()).isEqualTo(200);
        ResponseEntity<String> fastest = chat(key, "m-pricey", Map.of("X-Route-Preference", "fastest"));
        assertThat(fastest.getStatusCode().value()).isEqualTo(200);
        assertThat(bodyModel(fastest)).isEqualTo("m-cheap");   // the only healthy alternative
        assertThat(fastest.getHeaders().getFirst("X-Route-Preference")).isEqualTo("fastest");
    }

    // ── v1 qualification gate 4, Q04.13 (25 September 2026): Retry-After is honoured ──────────────────────────

    @Test
    @DisplayName("Q04.13 a 429 with Retry-After cools the named model: its fallback serves, and the provider is not asked again inside the window")
    void aRateLimitedModelWithAFallbackIsNotAskedAgainInsideItsRetryAfter() {
        RegistryFixture.registry()
                .model("m-limited").fallback("m-steady")
                .model("m-steady").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-limited", "m-steady").issue(admin);
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.model", equalTo("m-limited")))
                .atPriority(1)
                .willReturn(aResponse().withStatus(429).withHeader("Retry-After", "30")
                        .withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":{\"message\":\"rate limit exceeded\"}}")));

        for (int i = 0; i < 4; i++) {
            ResponseEntity<String> res = chat(key, "m-limited", Map.of());
            assertThat(res.getStatusCode().value()).as("request %d: %s", i, res.getBody()).isEqualTo(200);
            assertThat(bodyModel(res)).isEqualTo("m-steady");
        }

        providerMock.verify(1, postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(WireMock.matchingJsonPath("$.model", equalTo("m-limited"))));
    }

    @Test
    @DisplayName("Q04.13 with NO alternative the cooling model is still probed - the cooldown is advisory, never a refusal on its own")
    void aRateLimitedModelWithNoAlternativeIsStillProbed() {
        RegistryFixture.registry()
                .model("m-alone").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-alone").issue(admin);
        failModel("m-alone", 429, "{\"error\":{\"message\":\"rate limit exceeded\"}}");

        chat(key, "m-alone", Map.of());
        chat(key, "m-alone", Map.of());

        providerMock.verify(2, postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(WireMock.matchingJsonPath("$.model", equalTo("m-alone"))));
    }

    // ── The EXPLICIT fallback_model rung (label 15 — Rulings 1/2/3) ────────────

    @Test
    @DisplayName("EXPLICIT headline — fallback_model fires: the P3 scenario served via the declared fallback")
    void explicitFallbackServes() {
        RegistryFixture.registry()
                .model("m-flaky").fallback("m-safe")
                .model("m-safe").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-flaky", "m-safe").issue(admin);
        failModel("m-flaky", 500, "{\"error\":{\"message\":\"boom\"}}");

        ResponseEntity<String> res = chat(key, "m-flaky", Map.of());

        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(200);
        assertThat(bodyModel(res)).isEqualTo("m-safe");
        assertThat(res.getHeaders().getFirst("X-Attempted-Models")).isEqualTo("m-flaky,m-safe");
        assertThat(res.getHeaders().getFirst("X-Model-Resolution"))
                .contains("fallback(m-flaky -> m-safe, rung 15,");
    }

    @Test
    @DisplayName("EXPLICIT before family (Ruling 1) — the operator's fallback beats the family heuristic")
    void explicitBeatsFamilySibling() {
        RegistryFixture.registry()
                .model("m-a").family("fam-e").fallback("m-fb")
                .model("m-kin").family("fam-e")
                .model("m-fb").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-a", "m-kin", "m-fb").issue(admin);
        failModel("m-a", 500, "{\"error\":{\"message\":\"down\"}}");

        ResponseEntity<String> res = chat(key, "m-a", Map.of());

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(bodyModel(res)).as("explicit intent wins over the family heuristic").isEqualTo("m-fb");
        assertUpstreamNever("m-kin");
    }

    @Test
    @DisplayName("chain order authoritative (ruled) — cheapest does NOT reorder the declared chain")
    void chainOrderBeatsPreference() {
        RegistryFixture.registry()
                .model("m-a").fallback("m-b")
                .model("m-b").fallback("m-c").price("9", "9")
                .model("m-c").price("0.001", "0.001").done()   // cheaper — must still be tried AFTER m-b
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-a", "m-b", "m-c").issue(admin);
        failModel("m-a", 500, "{\"error\":{\"message\":\"down\"}}");

        ResponseEntity<String> res = chat(key, "m-a", Map.of("X-Route-Preference", "cheapest"));

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(bodyModel(res)).as("declared order, not price order").isEqualTo("m-b");
        assertUpstreamNever("m-c");
    }

    @Test
    @DisplayName("transitive chain (Ruling 2) — A→B→C all-fail-but-last serves C, link by link")
    void transitiveChainWalksLinkByLink() {
        RegistryFixture.registry()
                .model("m-a").fallback("m-b")
                .model("m-b").fallback("m-c")
                .model("m-c").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-a", "m-b", "m-c").issue(admin);
        failModel("m-a", 500, "{\"error\":{\"message\":\"down\"}}");
        failModel("m-b", 500, "{\"error\":{\"message\":\"down too\"}}");

        ResponseEntity<String> res = chat(key, "m-a", Map.of());

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(bodyModel(res)).isEqualTo("m-c");
        assertThat(res.getHeaders().getFirst("X-Attempted-Models")).isEqualTo("m-a,m-b,m-c");
    }

    @Test
    @org.junit.jupiter.api.Timeout(value = 20,
            threadMode = org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD)
    @DisplayName("cycle guard (Ruling 2) — A→B→A terminates: each tried once, honest 503, no loop")
    void cyclicChainTerminates() {
        RegistryFixture.registry()
                .model("m-x").fallback("m-y")
                .model("m-y").fallback("m-x").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-x", "m-y").issue(admin);
        failModel("m-x", 500, "{\"error\":{\"message\":\"down\"}}");
        failModel("m-y", 500, "{\"error\":{\"message\":\"down\"}}");

        ResponseEntity<String> res = chat(key, "m-x", Map.of());

        assertThat(res.getStatusCode().value()).isEqualTo(503);
        assertThat(res.getHeaders().getFirst("X-Attempted-Models"))
                .as("each cycle member attempted exactly once").isEqualTo("m-x,m-y");
    }

    @Test
    @DisplayName("invariant, allow-set leg (Ruling 3a) — a fallback outside E(r) is SKIPPED, never served")
    void explicitFallbackNeverBypassesAllowSet() {
        RegistryFixture.registry()
                .model("m-a").fallback("m-forbidden")
                .model("m-forbidden").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-a").issue(admin);   // fallback NOT granted
        failModel("m-a", 500, "{\"error\":{\"message\":\"down\"}}");

        ResponseEntity<String> res = chat(key, "m-a", Map.of());

        assertThat(res.getStatusCode().value())
                .as("exhaustion, never an out-of-contract serve (body: %s)", res.getBody())
                .isEqualTo(503);
        assertUpstreamNever("m-forbidden");
    }

    @Test
    @DisplayName("invariant, requirements leg (Ruling 3b) — a text-only fallback is SKIPPED for a vision request")
    void explicitFallbackNeverBypassesRequirements() {
        RegistryFixture.registry()
                .model("m-eyes").vision(true).fallback("m-blind")
                .model("m-blind").done()                        // text-only — cannot meet requires(r)
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-eyes", "m-blind").issue(admin);
        failModel("m-eyes", 500, "{\"error\":{\"message\":\"down\"}}");

        ResponseEntity<String> res = chatWithImage(key, "m-eyes");

        assertThat(res.getStatusCode().value())
                .as("the incapable fallback must not serve an image request (body: %s)", res.getBody())
                .isEqualTo(503);
        assertUpstreamNever("m-blind");
    }

    @Test
    @DisplayName("consistency mode — the EXPLICIT rung never fires (never a different model)")
    void explicitFallbackSuppressedUnderConsistency() {
        RegistryFixture.registry()
                .model("m-a").fallback("m-b")
                .model("m-b").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-a", "m-b").issue(admin);
        failModel("m-a", 500, "{\"error\":{\"message\":\"down\"}}");

        ResponseEntity<String> res = chat(key, "m-a", Map.of("X-Route-Mode", "consistency"));

        assertThat(res.getStatusCode().value()).isEqualTo(503);
        assertUpstreamNever("m-b");   // the declared fallback is still a DIFFERENT model
    }

    @Test
    @DisplayName("no-op when unset — a model with NO fallback_model ladders via family EXACTLY as before")
    void noFallbackModelBehavesIdentically() {
        RegistryFixture.registry()
                .model("m-plain").family("fam-n")               // no fallback_model set
                .model("m-plain-kin").family("fam-n").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-plain", "m-plain-kin").issue(admin);
        failModel("m-plain", 500, "{\"error\":{\"message\":\"down\"}}");

        ResponseEntity<String> res = chat(key, "m-plain", Map.of());

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(bodyModel(res)).isEqualTo("m-plain-kin");
        assertThat(res.getHeaders().getFirst("X-Attempted-Models")).isEqualTo("m-plain,m-plain-kin");
        assertThat(res.getHeaders().getFirst("X-Model-Resolution"))
                .as("the empty EXPLICIT rung is skipped — family still reports rung 2")
                .contains("rung 2,");
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private ResponseEntity<String> chat(String bearer, String model, Map<String, String> extraHeaders) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        extraHeaders.forEach(headers::set);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user",
                                "content", "ladder " + UUID.randomUUID()))), headers), String.class);
    }

    private ResponseEntity<String> chatWithImage(String bearer, String model) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user", "content", List.of(
                                Map.of("type", "text", "text", "look " + UUID.randomUUID()),
                                Map.of("type", "image_url", "image_url", Map.of("url", "https://x/i.png")))))),
                        headers), String.class);
    }

    private String bodyModel(ResponseEntity<String> res) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readTree(res.getBody()).path("model").asText();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private void assertUpstreamNever(String model) {
        providerMock.verify(0, postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(WireMock.matchingJsonPath("$.model", equalTo(model))));
    }

    private static double drift(io.micrometer.core.instrument.MeterRegistry meters, String kind) {
        var counter = meters.find("gateway.registry.drift_suspect").tag("kind", kind).counter();
        return counter == null ? 0.0 : counter.count();
    }
}
