package dev.pointsman.gateway.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import dev.pointsman.gateway.identity.IdentityAdminService;
import dev.pointsman.gateway.registry.Lifecycle;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.admin.RegistryModelRepository;
import dev.pointsman.gateway.registry.admin.RegistryProviderRepository;
import dev.pointsman.gateway.routing.CooldownCache;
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

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * T-9 — the transparency contract (REQ-S10-01..05): RFC 9745/8594 deprecation signaling with
 * REGISTRY-SOURCED values (absent fields omitted, never guessed), ACTIVE serves carry none, the
 * unified error-body schema across the four flavors, X-Served-Provider on serves, the directive
 * 400s, and the {@code service_tier} passthrough gate (REQ-S9-08). The X-Routing-Mode /
 * X-Route-Mode independence pin (V-14 hazard) lives here too.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class TransparencyContractTest {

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

    private final ObjectMapper json = new ObjectMapper();

    @BeforeEach
    void reset() {
        providerMock.resetAll();
        cooldownCache.clearAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody(ECHO)));
    }

    // -- Model aliasing disclosure: the provider's own model rides a header ------

    @Test
    @DisplayName("the provider's concrete model is disclosed on X-Provider-Model; the body stays the request's")
    void providerConcreteModelIsDisclosedOnTheHeaderNeverTheBody() {
        // The live finding: four of five vendors serve a concrete model different from the one
        // requested (deepseek-chat -> deepseek-v4-flash, gpt-4o-mini -> gpt-4o-mini-2024-07-18...)
        // and mapResponse builds the body's model from the REQUEST side. The ruling: disclose on
        // a header, never the body - the body is where the works-unchanged promise is most
        // load-bearing (a client matching response.model against what it sent must not break).
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody("""
                        {"id":"c","object":"chat.completion","model":"m-alias-2026-08-01",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"x"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}""")));
        RegistryFixture.registry().model("m-alias").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-alias").issue(admin);

        ResponseEntity<String> res = chat(key, "m-alias", Map.of());

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("X-Provider-Model"))
                .as("the provider's own claim, from ITS response - not the request-side echo")
                .isEqualTo("m-alias-2026-08-01");
        assertThat(res.getBody()).contains("\"model\":\"m-alias\"")
                .doesNotContain("m-alias-2026-08-01");
    }

    @Test
    @DisplayName("the header is ALWAYS present on a provider-served sync response, even when identical")
    void theHeaderIsAlwaysPresentEvenWhenTheProviderAgrees() {
        // Ruled always-present rather than present-only-on-divergence: absence is ambiguous
        // (older gateway, cache hit, streamed response, error path all lack the header), so
        // absence-as-agreement would be a false signal. A constant header lets a consumer alert
        // on divergence with one comparison and costs nothing to ignore.
        RegistryFixture.registry().model("m-same").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-same").issue(admin);

        ResponseEntity<String> res = chat(key, "m-same", Map.of());

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("X-Provider-Model"))
                .as("ECHO stub returns the requested model - the header still appears")
                .isEqualTo("m-same");
    }

    // ── REQ-S10-03: RFC deprecation signaling ──────────────────────────────────

    @Test
    @DisplayName("a DEPRECATED-served response carries Deprecation @unix-ts + Sunset http-date + successor Link")
    void deprecatedServeCarriesTheRfcHeaders() {
        Instant deprecatedAt = Instant.parse("2026-06-01T00:00:00Z");
        RegistryFixture.registry()
                .model("m-dep").lifecycle(Lifecycle.DEPRECATED).deprecatedAt(deprecatedAt)
                        .successor("m-next").family("f")
                .model("m-next").family("f").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-dep", "m-next").issue(admin);

        ResponseEntity<String> res = chat(key, "m-dep", Map.of());

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("Deprecation"))
                .as("RFC 9745: @unix-ts from the registry's deprecated_at")
                .isEqualTo("@" + deprecatedAt.getEpochSecond());
        assertThat(res.getHeaders().getFirst("Sunset"))
                .as("RFC 8594: IMF-fixdate of retirement_date (fixture default 2026-12-31)")
                .contains("Dec 2026").endsWith("GMT");
        assertThat(res.getHeaders().getFirst("Link"))
                .isEqualTo("</v1/models/m-next>; rel=\"successor-version\"");
    }

    @Test
    @DisplayName("an ACTIVE-served response carries NONE of the deprecation headers")
    void activeServeCarriesNoDeprecationHeaders() {
        RegistryFixture.registry().model("m-live").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-live").issue(admin);

        ResponseEntity<String> res = chat(key, "m-live", Map.of());

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("Deprecation")).isNull();
        assertThat(res.getHeaders().getFirst("Sunset")).isNull();
        assertThat(res.getHeaders().getFirst("Link")).isNull();
        // …and the serve headers that ARE always present:
        assertThat(res.getHeaders().getFirst("X-Served-Provider")).isEqualTo("openai");
    }

    // ── REQ-S10-04: one error-body schema, four flavors ────────────────────────

    @Test
    @DisplayName("the unified error schema holds across 403 / 400-capability / 400-preference / 503")
    void unifiedErrorSchemaAcrossTheFourFlavors() throws Exception {
        RegistryFixture.registry()
                .model("m-mine")
                .model("m-theirs").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-mine").issue(admin);

        // 403 model_not_allowed (+ details.allowed_models)
        JsonNode denied = errorOf(chat(key, "m-theirs", Map.of()), 403);
        assertThat(denied.path("code").asText()).isEqualTo("model_not_allowed");
        assertThat(denied.path("details").path("allowed_models").isArray()).isTrue();

        // 400 no_capable_model_allowed (+ details.missing_capability)
        ResponseEntity<String> capRes = chatWithImage(key, "m-mine");
        JsonNode incapable = errorOf(capRes, 400);
        assertThat(incapable.path("code").asText()).isEqualTo("no_capable_model_allowed");
        assertThat(incapable.path("details").path("missing_capability").asText()).contains("image");
        assertThat(capRes.getHeaders().getFirst("X-Missing-Capability")).contains("image");

        // 400 invalid_route_preference (closed enum fails loudly)
        JsonNode badPref = errorOf(chat(key, "m-mine", Map.of("X-Route-Preference", "fastet")), 400);
        assertThat(badPref.path("code").asText()).isEqualTo("invalid_route_preference");

        // 400 invalid_route_mode
        JsonNode badMode = errorOf(chat(key, "m-mine", Map.of("X-Route-Mode", "always")), 400);
        assertThat(badMode.path("code").asText()).isEqualTo("invalid_route_mode");

        // 503 all_allowed_models_unavailable (+ details.attempted_models) — kill every wire.
        providerMock.resetAll();
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(500).withBody("{\"error\":{\"message\":\"dead\"}}")));
        providerMock.stubFor(post(urlPathEqualTo("/v1/messages"))
                .willReturn(aResponse().withStatus(500).withBody("{}")));
        providerMock.stubFor(post(urlPathEqualTo("/api/chat"))
                .willReturn(aResponse().withStatus(500).withBody("{}")));
        JsonNode exhausted = errorOf(chat(key, "m-mine", Map.of()), 503);
        assertThat(exhausted.path("code").asText()).isEqualTo("all_allowed_models_unavailable");
        assertThat(exhausted.path("details").path("attempted_models").isArray()).isTrue();
        // The four legacy fields survive byte-compatible in every flavor.
        for (JsonNode e : List.of(denied, incapable, badPref, badMode, exhausted)) {
            assertThat(e.has("message") && e.has("type") && e.has("param") && e.has("code"))
                    .as("four-field envelope intact: %s", e).isTrue();
        }
    }

    // ── REQ-S9-08: service_tier gate ───────────────────────────────────────────

    @Test
    @DisplayName("service_tier forwards ONLY to a service_tiers-capable model; stripped otherwise; routing identical")
    void serviceTierGate() {
        RegistryFixture.registry()
                .model("m-tiered").serviceTiers(true)
                .model("m-plain").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-tiered", "m-plain").issue(admin);

        assertThat(chatBody(key, Map.of("model", "m-tiered", "service_tier", "flex"))
                .getStatusCode().value()).isEqualTo(200);
        providerMock.verify(1, com.github.tomakehurst.wiremock.client.WireMock
                .postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.service_tier", equalTo("flex"))));

        assertThat(chatBody(key, Map.of("model", "m-plain", "service_tier", "flex"))
                .getStatusCode().value()).as("identical routing for the non-supporting model")
                .isEqualTo(200);
        // The plain model's wire body carried NO service_tier (stripped, REQ-S9-08).
        providerMock.verify(0, com.github.tomakehurst.wiremock.client.WireMock
                .postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
                .withRequestBody(matchingJsonPath("$.model", equalTo("m-plain")))
                .withRequestBody(matchingJsonPath("$.service_tier")));
    }

    // ── V-14 hazard: X-Routing-Mode ≠ X-Route-Mode ─────────────────────────────

    @Test
    @DisplayName("X-Routing-Mode (smart override) and X-Route-Mode (ladder mode) are read independently")
    void routingModeAndRouteModeNeverCollide() {
        RegistryFixture.registry().model("m-live").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-live").issue(admin);

        // Both headers together: neither 400s, the ladder mode echoes, the request serves.
        ResponseEntity<String> res = chat(key, "m-live", Map.of(
                "X-Routing-Mode", "quality",          // pre-existing smart-routing override
                "X-Route-Mode", "consistency"));      // slice-② ladder mode

        assertThat(res.getStatusCode().value()).isEqualTo(200);
        assertThat(res.getHeaders().getFirst("X-Route-Mode")).isEqualTo("consistency");
        // And the value of ONE must never leak into the OTHER's parser: a value valid only for
        // X-Routing-Mode, sent as X-Route-Mode, is a 400 (proves separate parsers).
        assertThat(chat(key, "m-live", Map.of("X-Route-Mode", "quality"))
                .getStatusCode().value()).isEqualTo(400);
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private JsonNode errorOf(ResponseEntity<String> res, int expectedStatus) throws Exception {
        assertThat(res.getStatusCode().value()).as("body: %s", res.getBody()).isEqualTo(expectedStatus);
        return json.readTree(res.getBody()).path("error");
    }

    private ResponseEntity<String> chat(String bearer, String model, Map<String, String> extraHeaders) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        extraHeaders.forEach(headers::set);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user",
                                "content", "t9 " + UUID.randomUUID()))), headers), String.class);
    }

    private ResponseEntity<String> chatBody(String bearer, Map<String, Object> bodyExtras) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        Map<String, Object> body = new java.util.LinkedHashMap<>(bodyExtras);
        body.put("messages", List.of(Map.of("role", "user", "content", "tiered " + UUID.randomUUID())));
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> chatWithImage(String bearer, String model) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user", "content", List.of(
                                Map.of("type", "text", "text", "look"),
                                Map.of("type", "image_url", "image_url", Map.of("url", "https://x/i.png")))))),
                        headers), String.class);
    }

    // ── The tools flip, through the REAL pipeline ─────────────────────────────

    /** A tools-bearing chat request: the shape that now requires {@code Feature.TOOLS}. */
    private ResponseEntity<String> chatWithTools(String bearer, String model) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(bearer);
        return rest.postForEntity("http://localhost:" + port + "/v1/chat/completions",
                new HttpEntity<>(Map.of("model", model,
                        "messages", List.of(Map.of("role", "user", "content", "weather in Berlin?")),
                        "tools", List.of(Map.of("type", "function", "function", Map.of(
                                "name", "get_weather",
                                "description", "look up the weather",
                                "parameters", Map.of("type", "object"))))),
                        headers), String.class);
    }

    @Test
    void aToolsRequestIsRefusedByAModelThatDoesNotDeclareTheCapability() throws Exception {
        RegistryFixture.registry().model("m-text").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-text").issue(admin);

        // THE COROLLARY, THROUGH THE REAL PIPELINE. Every other pin on the flip tests a part -
        // extraction, or the gate predicate. This is the composition: an HTTP request, the
        // controller's extracted requires(r), the pinned snapshot, the allow-set, and the
        // capability filter, all in the path. Without it the arc's deliverable was asserted
        // everywhere except end to end.
        JsonNode error = errorOf(chatWithTools(key, "m-text"), 400);
        assertThat(error.path("code").asText()).isEqualTo("no_capable_model_allowed");
        assertThat(error.path("details").path("missing_capability").toString().toLowerCase(java.util.Locale.ROOT))
                .as("the refusal must NAME what is missing, or an operator cannot tell a "
                        + "misconfigured row from a genuinely incapable model")
                .contains("tools");
    }

    @Test
    void aToolsRequestRoutesToAModelThatDeclaresTheCapability() {
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody(ECHO)));
        RegistryFixture.registry().model("m-tools").tools(true).done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-tools").issue(admin);

        assertThat(chatWithTools(key, "m-tools").getStatusCode().value())
                .as("declaring the capability is the whole remedy - and it has to actually work, "
                        + "or the refusal above is a wall rather than a door")
                .isEqualTo(200);
    }

    @Test
    void anOrdinaryRequestIsUnaffectedByTheFlip() {
        providerMock.stubFor(post(urlPathEqualTo("/v1/chat/completions")).willReturn(aResponse()
                .withStatus(200).withHeader("Content-Type", "application/json").withBody(ECHO)));
        RegistryFixture.registry().model("m-text").done()
                .install(providerRepo, modelRepo, modelRegistry);
        String key = ScopeChainFixture.chain().key("m-text").issue(admin);

        assertThat(chat(key, "m-text", Map.of()).getStatusCode().value())
                .as("a model that declares nothing still serves ordinary traffic - the flip must "
                        + "narrow only requests that actually carry tools")
                .isEqualTo(200);
    }
}
