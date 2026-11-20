package dev.pointsman.gateway.routing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import dev.pointsman.gateway.identity.ApiKeyRepository;
import dev.pointsman.gateway.identity.AppRepository;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.identity.OrganizationRepository;
import dev.pointsman.gateway.identity.UserRepository;
import dev.pointsman.gateway.registry.Lifecycle;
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

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * T-4 — invariants 2, 3, 4, 6, 7 (one named test per invariant; the adversarial heavyweights
 * 1/8/9/10 live in {@link AllowSetEscapeInvariantTest}, {@link GateTwoInvariantTest} and
 * {@link IntentFidelityInvariantTest}).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // inv. 4 rig: a two-candidate tier whose primary will 404 with a typed model_not_found.
        "pointsman.routing.groups.grp-nf.strategy=priority",
        "pointsman.routing.groups.grp-nf.candidates[0].provider=openai",
        "pointsman.routing.groups.grp-nf.candidates[0].model=m-gone",
        "pointsman.routing.groups.grp-nf.candidates[0].weight=9",
        "pointsman.routing.groups.grp-nf.candidates[1].provider=openai",
        "pointsman.routing.groups.grp-nf.candidates[1].model=m-backup",
        "pointsman.routing.groups.grp-nf.candidates[1].weight=1",
})
@ActiveProfiles("test")
class PipelineInvariantsTest {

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

    private static final String ECHO_BODY = """
            {"id":"c-echo","object":"chat.completion",
             "model":"{{jsonPath request.body '$.model'}}",
             "choices":[{"index":0,"message":{"role":"assistant","content":"echoed"},"finish_reason":"stop"}],
             "usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}""";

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
    @Autowired ApiKeyRepository apiKeys;
    @Autowired OrganizationRepository orgs;
    @Autowired AppRepository apps;
    @Autowired UserRepository users;

    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void stubEcho() {
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json")
                .withBody(ECHO_BODY)));
    }

    // ── invariant 2 ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("inv. 2 — no request ever reaches a RETIRED model (named, or blank-cheapest bait)")
    void retiredNeverServed() {
        RegistryFixture.registry()
                .model("m-ret").lifecycle(Lifecycle.RETIRED).price("0.001", "0.001")  // cheapest bait
                .model("m-live").price("9", "9").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-ret", "m-live").issue(admin);

        // Named: the retired name (no successor) is evident intent outside A* → 403, zero upstream.
        assertThat(chat(key, "m-ret", "retired named, uniquely").getStatusCode().value())
                .isEqualTo(403);
        // Blank: m-ret is the CHEAPEST row — the blank flow's cheapest-eligible rung must skip it.
        assertThat(chat(key, null, "retired blank, uniquely").getStatusCode().value())
                .isEqualTo(200);
        assertUpstreamNever("m-ret");
    }

    // ── invariant 3 ────────────────────────────────────────────────────────────

    /** Covers REQ-S3-04 (ladder steps 2–5 are disclosure-bearing) at the HTTP contract layer. */
    @Test
    @DisplayName("inv. 3 — whenever requested ≠ served: body carries the served model AND a resolution header exists")
    void disclosureContract() throws Exception {
        RegistryFixture.registry()
                .model("m-canon").alias("m-nick")
                .model("m-new").family("f")
                .model("m-old").lifecycle(Lifecycle.RETIRED).successor("m-new").family("f").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-canon", "m-old", "m-new").issue(admin);

        for (String requested : List.of("m-nick", "m-canon-4-5", "m-old", "zz-garbage-name")) {
            ResponseEntity<String> res = chat(key, requested, "disclosure " + requested + " uniquely");
            assertThat(res.getStatusCode().value()).as("'%s' serves (body: %s)", requested, res.getBody())
                    .isEqualTo(200);
            String served = json.readTree(res.getBody()).path("model").asText();
            assertThat(served).as("body model is the SERVED model, not an echo of the request")
                    .isNotEqualTo(requested);
            assertThat(res.getHeaders().getFirst("X-Model-Resolution"))
                    .as("requested '%s' ≠ served '%s' ⇒ resolution header present", requested, served)
                    .isNotNull();
            assertThat(res.getHeaders().getFirst("X-Requested-Model")).isEqualTo(requested);
        }
    }

    // ── invariant 4 ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("inv. 4 — provider model_not_found is ROUTABLE under a permitting RepeatPolicy (ladder mechanics)")
    void typedModelNotFoundIsRoutable() {
        // The registry believes m-gone is alive; the provider 404s it with a typed
        // model_not_found. The routability property (LiteLLM #21540 class): the chain must
        // advance to the next eligible candidate — the drift EVENT is S9's, not this slice's.
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .inScenario("nf").whenScenarioStateIs(Scenario.STARTED)
                .willReturn(aResponse().withStatus(404).withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":{\"message\":\"The model 'm-gone' does not exist\","
                                + "\"type\":\"invalid_request_error\",\"code\":\"model_not_found\"}}"))
                .willSetStateTo("second"));
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .inScenario("nf").whenScenarioStateIs("second")
                .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                        .withBody(ECHO_BODY)));

        RegistryFixture.registry().model("m-gone").model("m-backup").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-gone", "m-backup").issue(admin);

        ResponseEntity<String> res = chat(key, "grp-nf", "typed nf, uniquely");

        assertThat(res.getStatusCode().value())
                .as("the typed 404 advanced the chain (body: %s)", res.getBody()).isEqualTo(200);
        // Echo template proves the SECOND REQUEST carried m-backup (a static stub body would
        // pass even if the gateway had just retried m-gone).
        assertUpstreamExactly("m-gone", 1);
        assertUpstreamExactly("m-backup", 1);
    }

    @Test
    @DisplayName("successor of gb3: in production a provider's typed 404 is surfaced to the caller and not sent again")
    void typedModelNotFoundIsSurfacedNotSentAgain() {
        repeatPolicyRouter.setRepeatPolicy(dev.pointsman.gateway.routing.RepeatPolicy.EVIDENCE_ONLY);   // production policy
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions"))
                .willReturn(aResponse().withStatus(404).withHeader("Content-Type", "application/json")
                        .withBody("{\"error\":{\"message\":\"The model 'm-gone' does not exist\","
                                + "\"type\":\"invalid_request_error\",\"code\":\"model_not_found\"}}")));
        RegistryFixture.registry().model("m-gone").model("m-backup").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-gone", "m-backup").issue(admin);

        ResponseEntity<String> res = chat(key, "grp-nf", "typed nf, production policy");

        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(404);
        assertUpstreamExactly("m-gone", 1);
        assertUpstreamExactly("m-backup", 0);
    }

    // ── invariant 5 ────────────────────────────────────────────────────────────

    /** Covers REQ-S3-05 (evident intent → DENIED, never laundering; SUBSTITUTE is the one opt-in). */
    @Test
    @DisplayName("inv. 5 — a denial is never laundered: outside-A* intent is 403, or an EXPLICIT disclosed substitute")
    void deniedIsNeverLaundered() {
        RegistryFixture.registry().model("m-mine").model("m-theirs").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-mine").issue(admin);

        // Default (on-denied: reject): evident intent outside A* → 403 model_not_allowed,
        // zero upstream — never a silent in-set answer.
        ResponseEntity<String> denied = chat(key, "m-theirs", "laundering denied, uniquely");
        assertThat(denied.getStatusCode().value()).isEqualTo(403);
        assertThat(denied.getBody()).contains("model_not_allowed");
        assertUpstreamNever("m-theirs");

        // The ONE sanctioned exception is explicit + disclosed: on-denied=substitute.
        admin.updateKeyPolicy(newestKeyId(), null, null, "substitute", null);
        ResponseEntity<String> substituted = chat(key, "m-theirs", "explicit substitute, uniquely");
        assertThat(substituted.getStatusCode().value()).isEqualTo(200);
        assertThat(substituted.getHeaders().getFirst("X-Model-Resolution"))
                .as("the substitution is DISCLOSED").isNotNull();
        assertUpstreamNever("m-theirs");        // still never the denied model itself
        assertUpstreamExactly("m-mine", 1);
    }

    private java.util.UUID newestKeyId() {
        return apiKeys.findAll().stream()
                .max(java.util.Comparator.comparing(dev.pointsman.gateway.identity.ApiKey::getCreatedAt))
                .orElseThrow().getId();
    }

    // ── invariant 6 ────────────────────────────────────────────────────────────

    /** Covers REQ-S3-06 (UNRESOLVABLE ≡ BLANK under the default mode) as an availability property. */
    @Test
    @DisplayName("inv. 6 — blank/unresolvable never 4xx while A* has a healthy eligible member")
    void blankNeverFails() {
        RegistryFixture.registry().model("m-a").price("1", "1").model("m-b").price("2", "2").done()
                .install(providerRepo, modelRepo, modelRegistry);
        List<ScopeChainFixture> chains = List.of(
                ScopeChainFixture.chain().key("m-a"),
                ScopeChainFixture.chain().key("m-a", "m-b"),
                ScopeChainFixture.chain().org("m-a", "m-b").keyInherit(),
                ScopeChainFixture.chain().org("m-a", "m-b").user("m-b").keyInherit(),
                ScopeChainFixture.chain().org("m-a", "m-b").app("m-a", "m-b").user("m-a").keyInherit(),
                ScopeChainFixture.chain().keyInherit(),
                ScopeChainFixture.chain().key("m-b").defaultModel("m-b"));
        int i = 0;
        for (ScopeChainFixture chain : chains) {
            String key = chain.issue(admin);
            i++;
            assertThat(chat(key, null, "blank chain " + i + " uniquely").getStatusCode().value())
                    .as("blank over chain #%d", i).isEqualTo(200);
            assertThat(chat(key, "utter-garbage-" + i, "unresolvable chain " + i + " uniquely")
                    .getStatusCode().value())
                    .as("unresolvable over chain #%d", i).isEqualTo(200);
        }
    }

    // ── invariant 7 ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("inv. 7 — lifecycle events reinterpret, never rewrite: allow-list rows are immutable")
    void allowListRowsAreNeverMutatedByLifecycle() {
        RegistryFixture.registry()
                .model("m-x").family("f")
                .model("m-y").family("f").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain()
                .org("m-x", "m-y").app("m-x", "m-y").user("m-x").key("m-x").issue(admin);

        List<String> before = allowListRows();

        // Retire m-x with successor m-y: the INTERPRETATION changes (successor serves)…
        modelRepo.findAll().stream().filter(m -> m.getModelId().equals("m-x")).forEach(m -> {
            m.setLifecycle(Lifecycle.RETIRED);
            m.setSuccessorModel("m-y");
            modelRepo.save(m);
        });
        modelRegistry.reload();
        assertThat(chat(key, "m-x", "inv7 redirect, uniquely").getStatusCode().value())
                .as("successor serves through the snapshot interpretation").isEqualTo(200);
        assertUpstreamExactly("m-y", 1);

        // …while every stored allow-policy row, at every level, is byte-identical.
        assertThat(allowListRows()).isEqualTo(before);
    }

    /** Every level's (policyKind, allowedModels) pair, rendered stably. */
    private List<String> allowListRows() {
        java.util.ArrayList<String> rows = new java.util.ArrayList<>();
        orgs.findAll().forEach(o -> rows.add("org:" + o.getAllowPolicy() + ":" + o.getAllowedModels()));
        apps.findAll().forEach(a -> rows.add("app:" + a.getAllowPolicy() + ":" + a.getAllowedModels()));
        users.findAll().forEach(u -> rows.add("user:" + u.getAllowPolicy() + ":" + u.getAllowedModels()));
        apiKeys.findAll().forEach(k -> rows.add("key:" + k.getAllowPolicy() + ":" + k.getAllowedModels()));
        return rows;
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private ResponseEntity<String> chat(String bearer, String model, String content) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        if (model != null) {
            body.put("model", model);
        }
        body.put("messages", List.of(Map.of("role", "user", "content", content)));
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers), String.class);
    }

    private void assertUpstreamNever(String model) {
        providerMock.verify(0, postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(WireMock.matchingJsonPath("$.model", WireMock.equalTo(model))));
    }

    private void assertUpstreamExactly(String model, int count) {
        providerMock.verify(count, postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(WireMock.matchingJsonPath("$.model", WireMock.equalTo(model))));
    }
}
